package jp.nokori.domain;

import jp.nokori.storage.JsonStore;
import jp.nokori.domain.Market.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;

final class JsonStoreTest {
    @TempDir Path temp;

    @Test void readsJackson2Dates() throws java.io.IOException {
        var file = temp.resolve("legacy.json");
        java.nio.file.Files.writeString(file, """
                {"nextId":2,"places":{"2":[{"id":"p","name":"Work","point":{"lat":35,"lon":139},
                "radiusMeters":500,"from":[6,15],"to":[18,0]}]},"shops":{},"lots":{"1":{
                "id":1,"shop":{"owner":1,"name":"Shop","address":"Station","point":{"lat":35,"lon":139}},
                "photoId":"photo","description":"Bread","price":500,"deadline":1798635600.000000000,
                "status":"AVAILABLE","buyer":null,"reservedUntil":null,"pickupCode":null,"watchers":[]}}}
                """);
        var state = new JsonStore(file).load();
        assertEquals(LocalTime.of(6, 15), state.places().get(2L).getFirst().from());
        assertEquals(Instant.ofEpochSecond(1798635600), state.lots().get(1L).deadline());
    }

    @Test void reloadsFullBookingAndWatchers() {
        var clock = Clock.fixed(Instant.parse("2027-01-01T07:00:00Z"), ZoneOffset.UTC);
        var file = temp.resolve("nokori.json");
        var market = new Market(new JsonStore(file), clock);
        var pin = new Point(35.65,139.7);
        market.registerShop(1, "Bakery", "Example address", pin);
        market.addPlace(2,"Work",pin,500,LocalTime.of(6,0),LocalTime.of(18,0));
        market.addPlace(3,"Work",pin,500,LocalTime.of(6,0),LocalTime.of(18,0));
        var published = market.publish(1,"telegram-photo-id","Full lot",600,clock.instant().plusSeconds(3600));
        var reserved = market.reserve(published.value().id(),2).value();
        assertTrue(market.watch(reserved.id(),3));
        var reopened = new Market(new JsonStore(file),clock);
        assertEquals(600,reopened.lot(reserved.id()).price());
        assertEquals(reserved.pickupCode(),reopened.booking(2).orElseThrow().pickupCode());
        assertEquals(java.util.Set.of(3L),reopened.lot(reserved.id()).watchers());
        assertEquals("Bakery",reopened.shop(1).orElseThrow().name());
        assertEquals("Work",reopened.places(2).getFirst().name());
        reopened.confirm(reserved.id(),1,reserved.pickupCode());
        assertEquals(Status.SOLD,new Market(new JsonStore(file),clock).lot(reserved.id()).status());
    }
}
