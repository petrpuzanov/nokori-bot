package jp.nokori.domain;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import jp.nokori.domain.Market.*;

/** Dependency-free smoke/regression suite; also invoked from the JUnit test. */
public final class MarketChecks {
    static final Instant START = Instant.parse("2027-01-01T07:00:00Z"); // 16:00 JST
    static final Point STATION = new Point(35.65,139.70);
    static final Point NEAR = new Point(35.6505,139.70);
    static final Point FAR = new Point(35.70,139.70);
    static class Memory implements Store {
        Snapshot snapshot = Snapshot.empty(); boolean fail;
        public Snapshot load() { return snapshot; }
        public void save(Snapshot s) { if (fail) throw new IllegalStateException("disk error"); snapshot = s; }
    }
    static class MutableClock extends Clock {
        Instant at = START;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId z) { return Clock.fixed(at, z); }
        public Instant instant() { return at; }
        void advance(Duration d) { at = at.plus(d); }
    }
    static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + "; actual " + actual);
    }
    static void check(boolean value) { if (!value) throw new AssertionError("Expected true"); }
    static void rejected(Runnable action) {
        try { action.run(); throw new AssertionError("Expected rejection"); } catch (IllegalArgumentException expected) {}
    }
    static void add(Market m, long user, Point p, String from, String to) {
        m.addPlace(user, "work", p, 500, LocalTime.parse(from), LocalTime.parse(to));
    }
    public static void main(String[] args) throws Exception {
        Memory store = new Memory(); MutableClock clock = new MutableClock(); Market m = new Market(store, clock);
        m.registerShop(1, "Bakery", "Tokyo demo address", STATION);
        add(m, 10, NEAR, "06:00", "18:00");
        add(m, 10, NEAR, "00:00", "00:00"); // same user must receive exactly one alert
        add(m, 11, NEAR, "06:00", "18:00");
        add(m, 12, FAR, "06:00", "18:00");
        add(m, 13, NEAR, "18:00", "22:00");
        var pub = m.publish(1, "photo-id", "All pastries", 600, START.plus(Duration.ofHours(3)));
        long id = pub.value().id();
        equal(Set.of(10L,11L), new HashSet<>(pub.notices().stream().map(Notice::recipient).toList()));
        equal(2, pub.notices().size());
        equal(1, m.availableFor(10).size()); equal(0, m.availableFor(12).size());
        equal(0, m.availableFor(13).size()); equal(600, m.lot(id).price());
        check(new Place("overnight","night",NEAR,500,LocalTime.of(23,0),LocalTime.of(5,0))
                .matches(STATION, Instant.parse("2027-01-01T16:00:00Z"))); // 01:00 JST
        check(!new Place("overnight","night",NEAR,500,LocalTime.of(23,0),LocalTime.of(5,0))
                .matches(STATION, START));
        var workers = Executors.newFixedThreadPool(2);
        var go = new CountDownLatch(1); AtomicInteger wins = new AtomicInteger();
        var futures = new ArrayList<Future<?>>();
        for (long user : List.of(10L,11L)) futures.add(workers.submit(() -> {
            try { go.await(); m.reserve(id,user); wins.incrementAndGet(); }
            catch (IllegalArgumentException expected) {}
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }));
        go.countDown(); for (var f : futures) f.get(); workers.shutdown();
        equal(1,wins.get()); Lot booked = m.lot(id); equal(Status.RESERVED, booked.status());
        equal(START.plus(Duration.ofMinutes(10)), booked.reservedUntil());
        long winner = booked.buyer(); long waiter = winner == 10 ? 11 : 10;
        check(m.watch(id,waiter)); check(m.watch(id,waiter)); check(!m.watch(id,winner));
        rejected(() -> m.cancel(id,waiter)); rejected(() -> m.confirm(id,waiter,booked.pickupCode()));
        rejected(() -> m.confirm(id,1,booked.pickupCode().equals("111111") ? "222222" : "111111"));
        clock.advance(Duration.ofMinutes(9)); equal(0,m.expire().size());
        clock.advance(Duration.ofMinutes(1)); var expiry = m.expire();
        equal(Status.AVAILABLE,m.lot(id).status());
        equal(1L,expiry.stream().filter(n->n.type()==NoticeType.REOPENED && n.recipient()==waiter).count());
        equal(0L,expiry.stream().filter(n->n.type()==NoticeType.REOPENED && n.recipient()!=waiter).count());
        equal(0,m.expire().size()); check(m.lot(id).watchers().isEmpty());
        var heldAgain = m.reserve(id,waiter).value();
        m.confirm(id,1,heldAgain.pickupCode()); equal(Status.SOLD,m.lot(id).status());
        rejected(() -> m.reserve(id,winner));
        equal(Status.SOLD,new Market(store,clock).lot(id).status());
        // Cancel before expiry and then close the sale window.
        var second = m.publish(1,"photo","",400,clock.instant().plus(Duration.ofMinutes(12))).value();
        m.reserve(second.id(),winner); m.watch(second.id(),waiter);
        var cancel = m.cancel(second.id(),winner);
        equal(Status.AVAILABLE,cancel.value().status());
        check(cancel.notices().stream().anyMatch(n->n.type()==NoticeType.REOPENED && n.recipient()==waiter));
        clock.advance(Duration.ofMinutes(3)); m.expire();
        equal(Status.EXPIRED,m.lot(second.id()).status()); rejected(()->m.reserve(second.id(),waiter));
        // Failure before commit must not expose the transition.
        long third = m.publish(1,"photo","",700,clock.instant().plus(Duration.ofHours(1))).value().id();
        store.fail=true; try { m.reserve(third,winner); throw new AssertionError("Expected disk failure"); }
        catch (IllegalStateException expected) {}
        equal(Status.AVAILABLE,m.lot(third).status()); store.fail=false;
        m.reserve(third,winner);
        long fourth = m.publish(1,"photo","",500,clock.instant().plus(Duration.ofHours(1))).value().id();
        rejected(()->m.reserve(fourth,winner));
        m.cancel(third,winner);
        m.withdraw(fourth,1); equal(Status.WITHDRAWN,m.lot(fourth).status());
        // Watcher outside active subscription hours must not receive a reopening alert.
        long fifth = m.publish(1,"photo","",500,clock.instant().plus(Duration.ofHours(4))).value().id();
        add(m,14,NEAR,"00:00","16:15");
        m.reserve(fifth,winner); check(m.watch(fifth,14)); clock.advance(Duration.ofMinutes(10));
        check(m.expire().stream().noneMatch(n->n.type()==NoticeType.REOPENED && n.recipient()==14));
        equal(Status.AVAILABLE,m.lot(fifth).status());
        System.out.println("PASS: geodistance, time windows, duplicate alerts, concurrent reservation, 10-minute expiry, selective re-alert, authorization, cancellation, closing, persistence boundary and one active booking.");
    }
}
