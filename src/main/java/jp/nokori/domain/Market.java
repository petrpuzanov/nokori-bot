package jp.nokori.domain;

import java.security.SecureRandom;
import java.time.*;
import java.util.*;

/** Single-process transaction boundary. Every transition is saved before becoming visible. */
public final class Market {
    public static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");
    public static final Duration HOLD = Duration.ofMinutes(10);
    public enum Status { AVAILABLE, RESERVED, SOLD, EXPIRED, WITHDRAWN }
    public enum NoticeType { NEW, REOPENED, RESERVED, RELEASED, SOLD, EXPIRED }

    public record Point(double lat, double lon) {
        public Point {
            if (!Double.isFinite(lat) || !Double.isFinite(lon) ||
                    Math.abs(lat) > 90 || Math.abs(lon) > 180)
                throw new IllegalArgumentException("Некорректная точка.");
        }
        public double distanceTo(Point other) {
            double dLat = Math.toRadians(other.lat - lat), dLon = Math.toRadians(other.lon - lon);
            double h = Math.pow(Math.sin(dLat / 2), 2) + Math.cos(Math.toRadians(lat)) *
                    Math.cos(Math.toRadians(other.lat)) * Math.pow(Math.sin(dLon / 2), 2);
            return 6371000 * 2 * Math.asin(Math.sqrt(Math.min(1, h)));
        }
    }
    public record Place(String id, String name, Point point, int radiusMeters, LocalTime from, LocalTime to) {
        public Place {
            Objects.requireNonNull(id); Objects.requireNonNull(point); Objects.requireNonNull(from); Objects.requireNonNull(to);
            if (name == null || name.isBlank() || name.length() > 100) throw new IllegalArgumentException("Название места: 1–100 символов.");
            if (radiusMeters < 100 || radiusMeters > 5000) throw new IllegalArgumentException("Радиус: от 100 до 5000 м.");
        }
        public boolean matches(Point shop, Instant at) {
            LocalTime time = at.atZone(TOKYO).toLocalTime();
            boolean active = from.equals(to) || (from.isBefore(to)
                    ? !time.isBefore(from) && time.isBefore(to)
                    : !time.isBefore(from) || time.isBefore(to));
            return active && point.distanceTo(shop) <= radiusMeters;
        }
    }
    public record Shop(long owner, String name, String address, Point point) {
        public Shop {
            if (name == null || name.isBlank() || name.length() > 100 ||
                    address == null || address.isBlank() || address.length() > 200)
                throw new IllegalArgumentException("Укажи название (до 100 символов) и адрес (до 200).");
            Objects.requireNonNull(point);
        }
    }
    public record Lot(long id, Shop shop, String photoId, String description, int price,
                      Instant deadline, Status status, Long buyer, Instant reservedUntil,
                      String pickupCode, Set<Long> watchers) {
        public Lot { watchers = Set.copyOf(watchers == null ? Set.of() : watchers); }
        Lot status(Status next, Long buyer, Instant until, String code, Set<Long> watchers) {
            return new Lot(id, shop, photoId, description, price, deadline, next, buyer, until, code, watchers);
        }
        public boolean canReserve(Instant at) {
            return status == Status.AVAILABLE && !at.plus(HOLD).isAfter(deadline);
        }
    }
    public record Snapshot(long nextId, Map<Long,List<Place>> places, Map<Long,Shop> shops, Map<Long,Lot> lots) {
        public static Snapshot empty() { return new Snapshot(1, Map.of(), Map.of(), Map.of()); }
    }
    public record Notice(NoticeType type, long recipient, long lotId) {}
    public record Change<T>(T value, List<Notice> notices) {
        public Change { notices = List.copyOf(notices); }
    }
    public interface Store {
        Snapshot load();
        void save(Snapshot snapshot);
    }
    private final Store store;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private Snapshot state;

    public Market(Store store, Clock clock) {
        this.store = Objects.requireNonNull(store);
        this.clock = Objects.requireNonNull(clock);
        this.state = Objects.requireNonNull(store.load());
    }
    public Instant now() { return clock.instant(); }
    private void commit(Snapshot next) { store.save(next); state = next; }
    private void updateLot(Lot lot) {
        var lots = new HashMap<>(state.lots()); lots.put(lot.id(), lot);
        commit(new Snapshot(state.nextId(), state.places(), state.shops(), Map.copyOf(lots)));
    }
    public synchronized List<Place> places(long user) { return List.copyOf(state.places().getOrDefault(user, List.of())); }
    public synchronized Place addPlace(long user, String name, Point point, int radius, LocalTime from, LocalTime to) {
        var place = new Place(UUID.randomUUID().toString().substring(0, 12), name, point, radius, from, to);
        var list = new ArrayList<>(places(user)); list.add(place);
        var all = new HashMap<>(state.places()); all.put(user, List.copyOf(list));
        commit(new Snapshot(state.nextId(), Map.copyOf(all), state.shops(), state.lots()));
        return place;
    }
    public synchronized boolean removePlace(long user, String id) {
        var list = new ArrayList<>(places(user));
        if (!list.removeIf(p -> p.id().equals(id))) return false;
        var all = new HashMap<>(state.places());
        if (list.isEmpty()) all.remove(user); else all.put(user, List.copyOf(list));
        commit(new Snapshot(state.nextId(), Map.copyOf(all), state.shops(), state.lots()));
        return true;
    }
    public synchronized Shop registerShop(long owner, String name, String address, Point point) {
        var shop = new Shop(owner, name, address, point);
        var all = new HashMap<>(state.shops()); all.put(owner, shop);
        commit(new Snapshot(state.nextId(), state.places(), Map.copyOf(all), state.lots())); return shop;
    }
    public synchronized Optional<Shop> shop(long owner) { return Optional.ofNullable(state.shops().get(owner)); }
    public synchronized List<Lot> ownLots(long seller) {
        return state.lots().values().stream().filter(l -> l.shop().owner() == seller)
                .sorted(Comparator.comparingLong(Lot::id).reversed()).toList();
    }
    public synchronized List<Lot> availableFor(long buyer) {
        var at = now();
        return state.lots().values().stream().filter(l -> l.shop().owner() != buyer &&
                l.canReserve(at) && matches(buyer, l.shop(), at))
                .sorted(Comparator.comparingLong(Lot::id).reversed()).toList();
    }
    public synchronized Optional<Lot> booking(long buyer) {
        Instant at = now();
        return state.lots().values().stream().filter(l -> l.status() == Status.RESERVED &&
                Objects.equals(l.buyer(), buyer) && at.isBefore(l.reservedUntil())).findFirst();
    }
    public synchronized Lot lot(long id) {
        Lot l = state.lots().get(id);
        if (l == null) throw new IllegalArgumentException("Лот не найден.");
        return l;
    }
    private boolean matches(long user, Shop shop, Instant at) {
        return places(user).stream().anyMatch(p -> p.matches(shop.point(), at));
    }
    private List<Notice> noticesForNew(Lot lot, Instant at) {
        return state.places().keySet().stream().filter(u -> u != lot.shop().owner() && matches(u, lot.shop(), at))
                .map(u -> new Notice(NoticeType.NEW, u, lot.id())).toList();
    }
    public synchronized Change<Lot> publish(long seller, String photo, String description, int price, Instant deadline) {
        var shop = shop(seller).orElseThrow(() -> new IllegalArgumentException("Сначала зарегистрируй магазин: /seller."));
        var at = now();
        if (photo == null || photo.isBlank()) throw new IllegalArgumentException("Нужна фотография.");
        if (description == null || description.length() > 300) throw new IllegalArgumentException("Описание: до 300 символов.");
        if (price < 1 || price > 100000) throw new IllegalArgumentException("Цена: от 1 до 100000 ¥.");
        if (deadline.isBefore(at.plus(HOLD))) throw new IllegalArgumentException("До конца выдачи должно быть не меньше 10 минут.");
        Lot l = new Lot(state.nextId(), shop, photo, description, price, deadline, Status.AVAILABLE, null, null, null, Set.of());
        var lots = new HashMap<>(state.lots()); lots.put(l.id(), l);
        commit(new Snapshot(l.id() + 1, state.places(), state.shops(), Map.copyOf(lots)));
        return new Change<>(l, noticesForNew(l, at));
    }
    public synchronized Change<Lot> reserve(long id, long buyer) {
        var l = lot(id); var at = now();
        if (l.shop().owner() == buyer) throw new IllegalArgumentException("Нельзя бронировать свой лот.");
        if (booking(buyer).isPresent()) throw new IllegalArgumentException("Сначала забери или отмени текущую бронь.");
        if (!l.canReserve(at)) throw new IllegalArgumentException("Лот недоступен или до конца выдачи меньше 10 минут.");
        var watchers = new HashSet<>(l.watchers()); watchers.remove(buyer);
        var reserved = l.status(Status.RESERVED, buyer, at.plus(HOLD),
                "%06d".formatted(random.nextInt(1_000_000)), watchers);
        updateLot(reserved);
        return new Change<>(reserved, List.of(new Notice(NoticeType.RESERVED, l.shop().owner(), id)));
    }
    public synchronized boolean watch(long id, long user) {
        var l = lot(id);
        if (l.status() != Status.RESERVED || !now().isBefore(l.reservedUntil()) ||
                l.shop().owner() == user || Objects.equals(l.buyer(), user)) return false;
        var watchers = new HashSet<>(l.watchers());
        if (watchers.add(user)) updateLot(l.status(l.status(), l.buyer(), l.reservedUntil(), l.pickupCode(), watchers));
        return true;
    }
    private Change<Lot> release(Lot l, Instant at) {
        boolean enoughTime = !at.plus(HOLD).isAfter(l.deadline());
        Status next = enoughTime ? Status.AVAILABLE : Status.EXPIRED;
        var reopened = l.status(next, null, null, null, Set.of());
        updateLot(reopened);
        var notifications = new ArrayList<Notice>();
        notifications.add(new Notice(NoticeType.RELEASED, l.shop().owner(), l.id()));
        if (l.buyer() != null) notifications.add(new Notice(NoticeType.RELEASED, l.buyer(), l.id()));
        if (enoughTime) l.watchers().stream().filter(u -> !Objects.equals(l.buyer(), u) && matches(u, l.shop(), at))
                .forEach(u -> notifications.add(new Notice(NoticeType.REOPENED, u, l.id())));
        return new Change<>(reopened, notifications);
    }
    public synchronized Change<Lot> cancel(long id, long buyer) {
        Lot l = lot(id);
        if (l.status() != Status.RESERVED || !Objects.equals(l.buyer(), buyer))
            throw new IllegalArgumentException("У тебя нет этой активной брони.");
        return release(l, now());
    }
    public synchronized Change<Lot> confirm(long id, long seller, String code) {
        Lot l = lot(id);
        if (l.shop().owner() != seller) throw new IllegalArgumentException("Это не твой лот.");
        if (l.status() != Status.RESERVED || !now().isBefore(l.reservedUntil()))
            throw new IllegalArgumentException("Активной брони нет.");
        if (!Objects.equals(l.pickupCode(), code)) throw new IllegalArgumentException("Неверный код выдачи.");
        var sold = l.status(Status.SOLD, null, null, null, Set.of()); updateLot(sold);
        return new Change<>(sold, List.of(new Notice(NoticeType.SOLD, l.buyer(), id)));
    }
    public synchronized Change<Lot> withdraw(long id, long seller) {
        Lot l = lot(id);
        if (l.shop().owner() != seller || l.status() != Status.AVAILABLE)
            throw new IllegalArgumentException("Снять можно только свой свободный лот.");
        var closed = l.status(Status.WITHDRAWN, null, null, null, Set.of()); updateLot(closed);
        return new Change<>(closed, List.of());
    }
    public synchronized List<Notice> expire() {
        var at = now(); var notices = new ArrayList<Notice>();
        for (Lot l : List.copyOf(state.lots().values())) {
            if (l.status() == Status.RESERVED && !at.isBefore(l.reservedUntil())) {
                notices.addAll(release(l, at).notices());
            } else if (l.status() == Status.AVAILABLE && at.plus(HOLD).isAfter(l.deadline())) {
                updateLot(l.status(Status.EXPIRED, null, null, null, Set.of()));
                notices.add(new Notice(NoticeType.EXPIRED, l.shop().owner(), l.id()));
            }
        }
        return List.copyOf(notices);
    }
}
