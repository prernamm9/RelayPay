package pay;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class RelayPay {
    public static void main(String[] args) {
        SpringApplication.run(RelayPay.class, args);
    }
}
