package jp.nokori;

import jp.nokori.bot.Bot;
import jp.nokori.domain.Market;
import jp.nokori.storage.JsonStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.nio.file.Path;
import java.time.Clock;

@SpringBootApplication
@EnableScheduling
public class NokoriApplication {
    public static void main(String[] args) { SpringApplication.run(NokoriApplication.class, args); }

    @Bean Market market(@Value("${nokori.data-file}") String file) {
        return new Market(new JsonStore(Path.of(file)), Clock.systemUTC());
    }
    @Bean Bot telegramBot(Market market, @Value("${nokori.telegram-token}") String token) {
        return new Bot(market, token);
    }
}
