package pay;

import java.security.*;
import java.security.spec.ECGenParameterSpec;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.lang.System.currentTimeMillis;
import static java.util.UUID.randomUUID;

@SpringBootTest(properties={
    "spring.datasource.url=${TEST_DB:jdbc:h2:mem:test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=20000}",
    "spring.datasource.username=relay"
})
class LedgerTest {
    @Autowired Ledger ledger;
    @Autowired JdbcTemplate db;
    UUID a=randomUUID(), b=randomUUID();
    KeyPair key;

    @BeforeEach void setUp() throws Exception {
        var gen=KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        key=gen.generateKeyPair();
        for(UUID id:List.of(a,b)){
            var r=new Ledger.Registration(id,Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
            ledger.register(r);
            ledger.register(r);
            assertEquals(1000000,balance(id));
        }
    }
    long balance(UUID wallet){
        return db.queryForObject("select balance from wallets where id=?",Long.class,wallet.toString());
    }
    Ledger.Order order(UUID from,UUID to,long amount,UUID original,long created) throws Exception {
        var o=new Ledger.Order(randomUUID(),from,to,amount,created,original,null);
        var signer=Signature.getInstance("SHA256withECDSAinP1363Format");
        signer.initSign(key.getPrivate());
        signer.update(o.message().getBytes(UTF_8));
        return new Ledger.Order(o.id(),from,to,amount,created,original,Base64.getEncoder().encodeToString(signer.sign()));
    }
    @AfterEach void checkLedger(){
        assertEquals(Map.of("drift",0L,"broken",0L),ledger.audit());
    }
    @Test void replayAndSingleRefund() throws Exception {
        var payment=order(a,b,600,null,currentTimeMillis());
        assertEquals(false,ledger.pay(payment).get("replay"));
        assertEquals(true,ledger.pay(payment).get("replay"));
        assertEquals(999400,balance(a));
        assertThrows(ResponseStatusException.class,()->ledger.pay(order(b,a,500,payment.id(),currentTimeMillis())));
        ledger.pay(order(b,a,600,payment.id(),currentTimeMillis()));
        assertThrows(ResponseStatusException.class,()->ledger.pay(order(b,a,600,payment.id(),currentTimeMillis())));
        assertEquals(1000000,balance(a));
    }
    @Test void alteredAndExpired() throws Exception {
        var o=order(a,b,100,null,currentTimeMillis());
        assertThrows(ResponseStatusException.class,()->ledger.pay(new Ledger.Order(o.id(),a,b,101,o.created(),null,o.signature())));
        assertThrows(ResponseStatusException.class,()->ledger.pay(order(a,b,100,null,currentTimeMillis()-90000000)));
        assertEquals(1000000,balance(a));
    }
    @Test void competingDebits() throws Exception {
        var accepted=new AtomicInteger();
        try(var pool=Executors.newFixedThreadPool(8)){
            List<Future<?>> jobs=new ArrayList<>();
            for(int i=0;i<24;i++){
                var o=order(a,b,100000,null,currentTimeMillis());
                jobs.add(pool.submit(()->{
                    try {ledger.pay(o); accepted.incrementAndGet();}
                    catch(ResponseStatusException e){assertEquals("Insufficient funds",e.getReason());}
                }));
            }
            for(var job:jobs) job.get();
        }
        assertEquals(10,accepted.get());
        assertEquals(0,balance(a));
        assertEquals(2000000,balance(b));
    }
    @Test void failedOutboxInsertRollsBackEverything() throws Exception {
        var o=order(a,b,100,null,currentTimeMillis());
        db.execute("alter table outbox add constraint simulate_failure check (payment <> '"+o.id()+"')");
        try {
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->ledger.pay(o));
            assertEquals(1000000,balance(a));
            assertEquals(1000000,balance(b));
        } finally {db.execute("alter table outbox drop constraint simulate_failure");}
        assertEquals(false,ledger.pay(o).get("replay"));
    }
    @Test void detectDrift(){
        db.update("update wallets set balance=balance+1 where id=?",a.toString());
        try {assertEquals(1L,ledger.audit().get("drift"));}
        finally {db.update("update wallets set balance=balance-1 where id=?",a.toString());}
    }
}
