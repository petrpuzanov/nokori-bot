package jp.nokori.bot;

import tools.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import jp.nokori.domain.Market;
import jp.nokori.domain.Market.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.*;

import static jp.nokori.bot.TelegramApi.button;

public final class Bot implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(Bot.class);
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(Market.TOKYO);
    private static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private final Market market;
    private final TelegramApi api, polling;
    private final Map<Long, Draft> drafts = new HashMap<>();
    private final ExecutorService delivery = Executors.newSingleThreadExecutor();
    private volatile boolean running = true;
    private Thread thread;

    private enum Step {
        PLACE_NAME, PLACE_PIN, PLACE_RADIUS, PLACE_HOURS, SHOP_NAME, SHOP_ADDRESS, SHOP_PIN,
        LOT_PHOTO, LOT_PRICE, LOT_DEADLINE
    }

    private static final class Draft {
        Step step;
        String name, address, photo, description = "";
        Point point;
        int number;

        Draft(Step step) {
            this.step = step;
        }
    }

    public Bot(Market market, String token) {
        this.market = market;
        this.api = new TelegramApi(token);
        this.polling = new TelegramApi(token);
    }

    @Override
    public void run(ApplicationArguments args) {
        api.call("setMyCommands", Map.of("commands", List.of(
                command("start", "Главное меню"), command("addplace", "Добавить место уведомлений"),
                command("places", "Мои места"), command("lots", "Доступные лоты"),
                command("mybooking", "Моя бронь"), command("seller", "Регистрация магазина"),
                command("publish", "Опубликовать лот"), command("sellerlots", "Лоты магазина"),
                command("help", "Помощь"), command("cancel", "Отменить ввод"))));
        thread = Thread.ofPlatform().name("telegram-long-poll").start(this::poll);
    }

    private static Map<String, String> command(String name, String description) {
        return Map.of("command", name, "description", description);
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (thread != null) thread.interrupt();
        delivery.shutdownNow();
    }

    private void poll() {
        long offset = 0;
        while (running) {
            try {
                JsonNode updates = polling.call("getUpdates", Map.of("offset", offset, "timeout", 25,
                        "allowed_updates", List.of("message", "callback_query")));
                for (JsonNode update : updates) {
                    offset = Math.max(offset, update.path("update_id").asLong() + 1);
                    try {
                        dispatch(market.expire());
                        handle(update);
                    } catch (Exception e) {
                        LOG.warn("Update failed: {}", e.getClass().getSimpleName());
                    }
                }
            } catch (RuntimeException e) {
                if (!running) break;
                LOG.warn("Polling unavailable: {}", e.getMessage());
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    @Scheduled(fixedDelay = 2000)
    public void sweep() {
        try {
            dispatch(market.expire());
        } catch (RuntimeException e) {
            LOG.warn("Expiry sweep failed: {}", e.getClass().getSimpleName());
        }
    }

    private void handle(JsonNode update) {
        JsonNode msg = update.path("message");
        JsonNode callback = update.path("callback_query");
        if (callback.isObject()) {
            api.answer(callback.path("id").asString());
            long uid = callback.path("from").path("id").asLong();
            if (!callback.path("message").path("chat").path("type").asString().equals("private") ||
                    uid != callback.path("message").path("chat").path("id").asLong()) return;
            userAction(uid, () -> callback(uid, callback.path("data").asString()));
        } else if (msg.isObject() && msg.path("chat").path("type").asString().equals("private")) {
            long uid = msg.path("chat").path("id").asLong();
            userAction(uid, () -> message(uid, msg));
        }
    }

    private void userAction(long uid, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException e) {
            api.text(uid, "⚠ " + e.getMessage());
        } catch (TelegramApi.ApiException e) {
            LOG.warn("Telegram action: {}", e.getMessage());
        } catch (RuntimeException e) {
            LOG.warn("Marketplace action failed: {}", e.getClass().getSimpleName());
            try {
                api.text(uid, "Не удалось выполнить действие. Проверь состояние лота и попробуй ещё раз.");
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void message(long uid, JsonNode msg) {
        String text = msg.path("text").asString("").strip();
        if (text.startsWith("/")) {
            String[] parts = text.split("\\s+", 3);
            String cmd = parts[0].split("@", 2)[0];
            switch (cmd) {
                case "/start", "/help" -> {
                    drafts.remove(uid);
                    api.text(uid, """
                            🍞 Nokori — еда рядом со скидкой

                            Покупатель:
                            /addplace — сохранить место, радиус и часы
                            /places — мои места
                            /lots — доступные предложения
                            /mybooking — активная бронь

                            Продавец:
                            /seller — зарегистрировать магазин
                            /publish — выставить весь лот на фото
                            /sellerlots — мои лоты
                            /deliver ID КОД — подтвердить оплату и выдачу

                            Оплата в магазине. Бронь держится 10 минут.
                            /cancel — прервать текущую настройку.
                            """);
                }
                case "/cancel" -> {
                    drafts.remove(uid);
                    api.text(uid, "Ввод отменён. Активная бронь не отменяется этой командой.");
                }
                case "/addplace" -> begin(uid, Step.PLACE_NAME, "Назови место (например, «Работа — станция Сибуя»).");
                case "/places" -> places(uid);
                case "/lots" -> {
                    var lots = market.availableFor(uid);
                    if (lots.isEmpty()) api.text(uid, "В твоих местах сейчас нет доступных лотов. /addplace");
                    else {
                        api.text(uid, "Доступные предложения: " + lots.size());
                        for (var lot : lots) show(uid, lot.id(), "");
                    }
                }
                case "/mybooking" -> market.booking(uid).ifPresentOrElse(l -> show(uid, l.id(), "Твоя бронь\n"),
                        () -> api.text(uid, "Активной брони нет."));
                case "/seller" -> begin(uid, Step.SHOP_NAME, "Название магазина?");
                case "/publish" -> {
                    if (market.shop(uid).isEmpty()) throw new IllegalArgumentException("Сначала /seller.");
                    begin(uid, Step.LOT_PHOTO, "Пришли одну фотографию ВСЕГО лота. Подпись к фото — описание (до 300 символов).");
                }
                case "/sellerlots" -> {
                    var lots = market.ownLots(uid);
                    if (lots.isEmpty()) api.text(uid, "Лотов нет. /publish");
                    else for (var lot : lots.stream().limit(20).toList()) show(uid, lot.id(), "Твой лот\n");
                }
                case "/deliver" -> {
                    if (parts.length != 3 || !parts[2].matches("[0-9]{6}"))
                        throw new IllegalArgumentException("Формат: /deliver ID КОД (6 цифр).");
                    var result = market.confirm(Long.parseLong(parts[1]), uid, parts[2]);
                    dispatch(result.notices());
                    api.text(uid, "✅ Лот #" + result.value().id() + " выдан.");
                }
                default -> api.text(uid, "Список команд: /help");
            }
            return;
        }
        Draft d = drafts.get(uid);
        if (d == null) {
            api.text(uid, "Выбери действие в /help.");
            return;
        }
        switch (d.step) {
            case PLACE_NAME -> {
                d.name = required(text, 100);
                d.step = Step.PLACE_PIN;
                api.text(uid, "Прикрепи точку на карте: скрепка → Геопозиция → выбери нужное место на карте (необязательно текущее). Можно также прислать широту,долготу.");
            }
            case PLACE_PIN -> {
                d.point = point(msg, text);
                d.step = Step.PLACE_RADIUS;
                api.text(uid, "Радиус уведомлений в метрах: от 100 до 5000. Например, 500.");
            }
            case PLACE_RADIUS -> {
                d.number = Integer.parseInt(text);
                if (d.number < 100 || d.number > 5000) throw new IllegalArgumentException("Радиус 100–5000 м.");
                d.step = Step.PLACE_HOURS;
                api.text(uid, "Часы уведомлений по Токио, например 06:00-18:00. Для круглосуточных: 00:00-00:00.");
            }
            case PLACE_HOURS -> {
                String[] range = text.split("\\s*[-–]\\s*");
                if (range.length != 2) throw new IllegalArgumentException("Формат 06:00-18:00.");
                LocalTime from = parseTime(range[0]), to = parseTime(range[1]);
                market.addPlace(uid, d.name, d.point, d.number, from, to);
                drafts.remove(uid);
                api.text(uid, "✅ Место сохранено. Новые предложения будут приходить в указанные часы. /places");
            }
            case SHOP_NAME -> {
                d.name = required(text, 100);
                d.step = Step.SHOP_ADDRESS;
                api.text(uid, "Адрес магазина (как его увидит покупатель)?");
            }
            case SHOP_ADDRESS -> {
                d.address = required(text, 200);
                d.step = Step.SHOP_PIN;
                api.text(uid, "Прикрепи точку магазина на карте или пришли широту,долготу.");
            }
            case SHOP_PIN -> {
                market.registerShop(uid, d.name, d.address, point(msg, text));
                drafts.remove(uid);
                api.text(uid, "✅ Магазин зарегистрирован. /publish — опубликовать лот.");
            }
            case LOT_PHOTO -> {
                var photos = msg.path("photo");
                if (!photos.isArray() || photos.isEmpty())
                    throw new IllegalArgumentException("Нужна именно фотография.");
                d.photo = photos.get(photos.size() - 1).path("file_id").asString();
                d.description = msg.path("caption").asString("").strip();
                if (d.description.length() > 300)
                    throw new IllegalArgumentException("Описание до 300 символов. Пришли фото ещё раз.");
                d.step = Step.LOT_PRICE;
                api.text(uid, "Цена ВСЕГО лота в иенах? Например: 600.");
            }
            case LOT_PRICE -> {
                d.number = Integer.parseInt(text);
                if (d.number < 1 || d.number > 100000) throw new IllegalArgumentException("Цена 1–100000 ¥.");
                d.step = Step.LOT_DEADLINE;
                api.text(uid, "До какого времени можно забрать лот? Сегодня: 20:00, либо дата и время: 2027-01-02 20:00 (JST). Только безопасная к продаже еда.");
            }
            case LOT_DEADLINE -> {
                Instant deadline = parseDeadline(text);
                var result = market.publish(uid, d.photo, d.description, d.number, deadline);
                drafts.remove(uid);
                dispatch(result.notices());
                api.text(uid, "✅ Лот #" + result.value().id() + " опубликован. Подходящих получателей: " + result.notices().size() + ".");
                show(uid, result.value().id(), "");
            }
        }
    }

    private void begin(long uid, Step step, String prompt) {
        drafts.put(uid, new Draft(step));
        api.text(uid, prompt);
    }

    private static String required(String text, int max) {
        if (text.isBlank() || text.length() > max)
            throw new IllegalArgumentException("Введи текст до " + max + " символов.");
        return text;
    }

    private static Point point(JsonNode msg, String text) {
        var pin = msg.path("location");
        if (pin.isObject())
            return new Point(pin.path("latitude").asDouble(Double.NaN), pin.path("longitude").asDouble(Double.NaN));
        String[] parts = text.split("\\s*,\\s*");
        if (parts.length != 2) throw new IllegalArgumentException("Пришли точку через Telegram или широту,долготу.");
        try {
            return new Point(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Неверные координаты.");
        }
    }

    private static LocalTime parseTime(String value) {
        try {
            return LocalTime.parse(value);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Время нужно в формате ЧЧ:ММ.");
        }
    }

    private Instant parseDeadline(String text) {
        try {
            LocalDateTime time = text.length() == 5
                    ? LocalDateTime.of(market.now().atZone(Market.TOKYO).toLocalDate(), LocalTime.parse(text))
                    : LocalDateTime.parse(text, INPUT);
            return time.atZone(Market.TOKYO).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Введи ЧЧ:ММ или ГГГГ-ММ-ДД ЧЧ:ММ.");
        }
    }

    private void places(long uid) {
        var saved = market.places(uid);
        if (saved.isEmpty()) {
            api.text(uid, "Нет сохранённых мест. /addplace");
            return;
        }
        for (Place p : saved) {
            api.text(uid, p.name() + "\nРадиус " + p.radiusMeters() + " м · " + TIME.format(p.from())
                            + "–" + TIME.format(p.to()) + " JST" + (p.from().equals(p.to()) ? " (24 часа)" : ""),
                    List.of(List.of(button("Удалить место", "place:" + p.id()))));
        }
    }

    private void callback(long uid, String data) {
        String[] parts = data.split(":", 2);
        if (parts.length != 2) return;
        if (parts[0].equals("place")) {
            api.text(uid, market.removePlace(uid, parts[1]) ? "Место удалено." : "Место уже удалено.");
            return;
        }
        long id = Long.parseLong(parts[1]);
        switch (parts[0]) {
            case "view" -> show(uid, id, "");
            case "reserve" -> {
                try {
                    var result = market.reserve(id, uid);
                    dispatch(result.notices());
                    show(uid, id, "✅ Забронировано на 10 минут!\n");
                } catch (IllegalArgumentException e) {
                    api.text(uid, e.getMessage());
                    show(uid, id, "");
                }
            }
            case "watch" -> {
                if (market.watch(id, uid))
                    api.text(uid, "🔔 Сообщим, если лот снова станет доступен в твоём районе и в выбранные часы.");
                else show(uid, id, "Статус изменился.\n");
            }
            case "cancel" -> {
                var result = market.cancel(id, uid);
                dispatch(result.notices());
                api.text(uid, "Бронь отменена.");
            }
            case "withdraw" -> {
                market.withdraw(id, uid);
                api.text(uid, "Лот снят с продажи.");
            }
        }
    }

    private static String status(Status s) {
        return switch (s) {
            case AVAILABLE -> "🟢 Доступен";
            case RESERVED -> "🟡 Забронирован";
            case SOLD -> "✅ Продан";
            case EXPIRED -> "⌛ Срок продажи завершён";
            case WITHDRAWN -> "⚪ Снят с продажи";
        };
    }

    private void show(long uid, long id, String intro) {
        Lot l = market.lot(id);
        var lines = new StringBuilder(intro).append("Лот #").append(id).append(" · ").append(status(l.status()))
                .append("\n").append(l.shop().name()).append("\n").append(l.shop().address())
                .append("\n").append(l.description().isBlank() ? "Весь лот на фотографии" : l.description())
                .append("\nЦена всего лота: ¥").append(l.price()).append("\nЗабрать до: ")
                .append(DISPLAY.format(l.deadline())).append(" JST\nОплата на кассе.");
        boolean owner = l.shop().owner() == uid, buyer = Objects.equals(l.buyer(), uid);
        var rows = new ArrayList<List<Map<String, String>>>();
        if (owner && l.status() == Status.AVAILABLE)
            rows.add(List.of(button("Снять с продажи", "withdraw:" + id)));
        else if (!owner && l.canReserve(market.now()))
            rows.add(List.of(button("Забронировать на 10 минут", "reserve:" + id)));
        else if (l.status() == Status.RESERVED && buyer) {
            lines.append("\nБронь до ").append(DISPLAY.format(l.reservedUntil()))
                    .append(" JST\nКод выдачи: ").append(l.pickupCode()).append("\nПокажи код продавцу после оплаты.");
            rows.add(List.of(button("Отменить бронь", "cancel:" + id)));
        } else if (l.status() == Status.RESERVED && owner) {
            lines.append("\nБронь до ").append(DISPLAY.format(l.reservedUntil()))
                    .append(" JST\nПосле оплаты введи /deliver ").append(id).append(" КОД");
        } else if (l.status() == Status.RESERVED) {
            rows.add(List.of(button("Сообщить, если освободится", "watch:" + id)));
        }
        rows.add(List.of(button("Обновить статус", "view:" + id)));
        api.photo(uid, l.photoId(), lines.toString(), rows);
    }

    private void dispatch(List<Notice> notices) {
        if (notices.isEmpty()) return;
        // In-process queue: slow broadcast never blocks the reservation transaction or poller.
        delivery.submit(() -> {
            for (Notice n : notices) {
                try {
                    notifyUser(n);
                } catch (RuntimeException e) {
                    LOG.warn("Notification {} for lot #{} failed: {}", n.type(), n.lotId(), e.getClass().getSimpleName());
                }
            }
        });
    }

    private void notifyUser(Notice n) {
        switch (n.type()) {
            case NEW -> show(n.recipient(), n.lotId(), "🍞 Новый лот рядом с твоим местом!\n");
            case REOPENED -> show(n.recipient(), n.lotId(), "🔔 Лот снова свободен!\n");
            case RESERVED ->
                    api.text(n.recipient(), "Лот #" + n.lotId() + " забронирован. После получения оплаты: /deliver " + n.lotId() + " КОД.",
                            List.of(List.of(button("Статус лота", "view:" + n.lotId()))));
            case RELEASED -> api.text(n.recipient(), "Бронь лота #" + n.lotId() + " завершилась без выдачи.",
                    List.of(List.of(button("Статус лота", "view:" + n.lotId()))));
            case SOLD -> api.text(n.recipient(), "✅ Лот #" + n.lotId() + " получен. Спасибо!");
            case EXPIRED -> api.text(n.recipient(), "⌛ Лот #" + n.lotId() + " снят по времени.");
        }
    }
}
