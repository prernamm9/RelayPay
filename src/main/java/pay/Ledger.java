package pay;

import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.lang.System.currentTimeMillis;
import static org.springframework.http.HttpStatus.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class Ledger {
    private final JdbcTemplate db;
    public Ledger(JdbcTemplate db) { this.db = db; }

    public record Registration(UUID id, String key) {}
    public record Order(UUID id, UUID payer, UUID recipient, long amount, long created,
                        UUID original, String signature) {
        String message() {
            return "relay-v1|" + id + "|" + payer + "|" + recipient + "|" + amount + "|" +
                    created + "|" + (original == null ? "" : original);
        }
    }

    static void require(boolean ok, String reason) {
        if (!ok) throw new ResponseStatusException(UNPROCESSABLE_ENTITY, reason);
    }

    private ECPublicKey decode(String key) throws GeneralSecurityException {
        var bytes = Base64.getDecoder().decode(key);
        var ec = (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(bytes));
        require(ec.getParams().getCurve().getField().getFieldSize() == 256, "Expected a P-256 key");
        return ec;
    }

    private void verify(String wallet, String message, String signature) {
        var keys = db.queryForList("select public_key from wallets where id=?", String.class, wallet);
        require(!keys.isEmpty(), "Unknown signer");
        try {
            var check = Signature.getInstance("SHA256withECDSAinP1363Format");
            check.initVerify(decode(keys.getFirst()));
            check.update(message.getBytes(UTF_8));
            require(signature != null && check.verify(Base64.getDecoder().decode(signature)), "Invalid signature");
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new ResponseStatusException(UNAUTHORIZED, "Malformed proof");
        }
    }

    @PostMapping("/wallets")
    @Transactional
    public void register(@RequestBody Registration r) {
        require(r.id != null && r.key != null && r.key.length() < 256, "Bad registration");
        String id = r.id.toString();
        try { decode(r.key); } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new ResponseStatusException(BAD_REQUEST, "Invalid public key");
        }
        // Serialize faucet grants, including retries after a lost response.
        lock("reserve");
        var existing = db.queryForList("select public_key from wallets where id=?", String.class, id);
        if (!existing.isEmpty()) {
            require(existing.getFirst().equals(r.key), "Wallet already registered");
            return;
        }
        db.update("insert into wallets(id,public_key) values (?,?)", id, r.key);
        book(UUID.randomUUID().toString(), "reserve", id, 1000000, currentTimeMillis(), null, "seed");
    }

    private long lock(String id) {
        var balances = db.queryForList("select balance from wallets where id=? for update", Long.class, id);
        require(!balances.isEmpty(), "Wallet does not exist");
        return balances.getFirst();
    }

    @PostMapping("/payments")
    @Transactional
    public Map<String,Object> pay(@RequestBody Order o) {
        require(o.id != null && o.payer != null && o.recipient != null && !o.payer.equals(o.recipient),
                "Choose two different wallets");
        require(o.amount > 0 && o.amount <= 100000000, "Amount outside demo limits");
        String from = o.payer.toString(), to = o.recipient.toString(), id = o.id.toString();
        String original = o.original == null ? null : o.original.toString();
        verify(from, o.message(), o.signature);
        // Acquire the same order for both directions, then check replay before funds and expiry.
        boolean first = from.compareTo(to) < 0;
        long a = lock(first ? from : to);
        long b = lock(first ? to : from);
        if (count("select count(*) from payments where id=?", id) != 0) {
            require(count("""
                select count(*) from payments where id=? and payer=? and recipient=? and amount=?
                and created=? and coalesce(original_id,'')=?
                """, id, from, to, o.amount, o.created, Objects.toString(original,"")) == 1, "ID conflict");
            return Map.of("id", id, "replay", true);
        }
        long now = currentTimeMillis();
        require(o.created >= now - 86400000 && o.created <= now + 60000, "Payment expired or clock incorrect");
        require((first ? a : b) >= o.amount, "Insufficient funds");
        if (original != null) {
            require(count("""
                select count(*) from payments where id=? and payer=? and recipient=?
                and amount=? and original_id is null
                """, original, to, from, o.amount) == 1, "Invalid refund");
            require(count("select count(*) from payments where original_id=?", original) == 0, "Already refunded");
        }
        book(id, from, to, o.amount, o.created, original, o.signature);
        return Map.of("id", id, "replay", false);
    }

    private long count(String sql, Object... values) {
        return db.queryForObject(sql, Long.class, values);
    }

    private void book(String id, String from, String to, long amount, long created, String original, String proof) {
        db.update("insert into payments values (?,?,?,?,?,?,?,?)", id, from, to, amount, created,
                  currentTimeMillis(), original, proof);
        db.update("insert into entries values (?,?,?),(?,?,?)", id, from, -amount, id, to, amount);
        db.update("update wallets set balance=balance-? where id=?", amount, from);
        db.update("update wallets set balance=balance+? where id=?", amount, to);
        db.update("insert into outbox(payment) values (?)", id);
    }

    @GetMapping("/wallets/{id}")
    @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> snapshot(@PathVariable UUID id, @RequestHeader("X-Time") long time,
                                       @RequestHeader("X-Proof") String proof) {
        require(time >= currentTimeMillis()-60000 && time <= currentTimeMillis()+60000, "Clock mismatch");
        String w = id.toString();
        verify(w, "read-v1|" + w + "|" + time, proof);
        return Map.of("balance", count("select balance from wallets where id=?", w),
            "history", db.queryForList("""
                select p.id,p.payer,p.recipient,p.amount,p.settled,p.original_id,r.id as refund
                from payments p left join payments r on r.original_id=p.id
                where p.payer=? or p.recipient=? order by p.settled desc limit 100
                """, w,w));
    }

    @GetMapping("/audit")
    public Map<String,Long> audit() {
        return db.queryForMap("""
            select (select count(*) from wallets w where w.balance <>
              coalesce((select sum(delta) from entries e where e.wallet=w.id),0)) as drift,
              (select count(*) from payments p where
                 (select count(*) from entries e where e.payment=p.id)<>2 or
                 not exists(select 1 from entries e where e.payment=p.id and e.wallet=p.payer and e.delta=-p.amount) or
                 not exists(select 1 from entries e where e.payment=p.id and e.wallet=p.recipient and e.delta=p.amount)
              ) as broken
            """).entrySet().stream().collect(java.util.stream.Collectors.toMap(
                e -> e.getKey().toLowerCase(Locale.ROOT), e -> ((Number)e.getValue()).longValue()));
    }
}
