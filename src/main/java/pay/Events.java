package pay;

import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.LoggerFactory;

@Component
class Metrics {
    private final Ledger ledger;
    private final MeterRegistry metrics;
    Metrics(Ledger ledger, JdbcTemplate db, MeterRegistry metrics) {
        this.ledger = ledger;
        this.metrics = metrics;
        metrics.gauge("relay.discrepancies", errors);
        metrics.gauge("relay.transfers", db, d -> d.queryForObject(
            "select count(*) from payments where payer<>'reserve'", Long.class));
        metrics.gauge("relay.pending", db, d -> d.queryForObject(
            "select count(*) from outbox where published=false", Long.class));
    }
    @Scheduled(fixedDelay=15000)
    void check() {
        var result = ledger.audit();
        errors.set(result.get("drift")+result.get("broken"));
    }
    private final java.util.concurrent.atomic.AtomicLong errors = new java.util.concurrent.atomic.AtomicLong();
}

@Component
@ConditionalOnProperty(name="relay.events", havingValue="true")
class Events {
    private final KafkaTemplate<String,String> kafka;
    private final StringRedisTemplate redis;
    private final JdbcTemplate db;
    Events(KafkaTemplate<String,String> kafka, StringRedisTemplate redis, JdbcTemplate db) {
        this.kafka=kafka;
        this.redis=redis;
        this.db=db;
    }

    // Atomic lease allows multiple publishers. A crash after send can redeliver the same ID.
    @Scheduled(fixedDelay=1000)
    void publish() {
        var ids=db.queryForList("""
            select payment from outbox where published=false and due<=? order by due limit 25
            """,String.class,System.currentTimeMillis());
        for (String id:ids) {
            long now=System.currentTimeMillis();
            if (db.update("""
                update outbox set due=?, attempts=attempts+1 where payment=? and published=false and due<=?
                """,now+60000,id,now)==0) continue;
            try {
                kafka.send("relay.settled",id,id).get(15,TimeUnit.SECONDS);
                db.update("update outbox set published=true where payment=?",id);
            } catch(Exception ex) {
                int tries=db.queryForObject("select attempts from outbox where payment=?",Integer.class,id);
                db.update("update outbox set due=? where payment=? and published=false",
                    System.currentTimeMillis()+(1000L << Math.min(tries,8)),id);
                LoggerFactory.getLogger(Events.class).warn("Retry scheduled for {}",id,ex);
                if(ex instanceof InterruptedException) Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // Rebuildable activity index, never consulted to decide whether money moved.
    @org.springframework.kafka.annotation.KafkaListener(topics="relay.settled",groupId="relay-monitor",
        properties="auto.offset.reset=earliest")
    void index(String id) {
        Long time=db.queryForObject("select settled from payments where id=?",Long.class,id);
        redis.opsForZSet().add("relay:activity",id,time);
    }
}
