package ru.energosbyt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

/** Публикует показания и платежи по выставленным счетам, проходя расчётные месяцы по порядку. */
public final class Streamer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private Streamer() { }

    /**
     * Публикует ежедневные показания и платежи, ожидая подтверждения отправки за каждый месяц.
     * Новый счётчик начинает отсчёт с нуля. Из каждых десяти счетов один остаётся открытым,
     * один оплачивается двумя платежами, остальные оплачиваются целиком одним платежом.
     *
     * @throws IllegalStateException если отсутствуют счета за месяц или их не удалось прочитать
     * @throws Exception при ошибке сериализации или отправки сообщения
     */
    public static void run() throws Exception {
        Properties config = new Properties();
        config.put("bootstrap.servers", ClickHouse.required("KAFKA_INTERNAL"));
        config.put("linger.ms", "10");
        config.put("batch.size", "65536");
        config.put("compression.type", "lz4");
        ClickHouse ch = new ClickHouse();
        AtomicReference<Exception> failure = new AtomicReference<>();
        Map<Long, long[]> meters = new HashMap<>();
        try (var producer = new KafkaProducer<String, String>(config, new StringSerializer(), new StringSerializer())) {
            for (YearMonth month = YearMonth.from(DataGenerator.START); !month.isAfter(YearMonth.from(DataGenerator.END));
                 month = month.plusMonths(1)) {
                JsonNode invoices = ch.rows("SELECT realty_id,user_id,tariff_id,gauge_id,price,deadline FROM fact_invoice_dist "
                        + "WHERE toDate(created_at)={last:Date} ORDER BY realty_id", Map.of("last", month.atEndOfMonth()));
                if (invoices.isEmpty()) throw new IllegalStateException("Missing invoices for " + month);
                for (JsonNode invoice : invoices) {
                    long id = invoice.get("realty_id").asLong();
                    long user = invoice.get("user_id").asLong();
                    long gauge = invoice.get("gauge_id").asLong();
                    long[] meter = meters.computeIfAbsent(gauge, ignored -> new long[2]);
                    for (int d = 1; d <= month.lengthOfMonth(); d++) {
                        LocalDate date = month.atDay(d);
                        long index = ChronoUnit.DAYS.between(DataGenerator.START, date);
                        meter[0] += DataGenerator.dayConsumption(id, index);
                        meter[1] += DataGenerator.nightConsumption(id, index);
                        send(producer, failure, "gauges", id, Map.of("realty_id", id, "user_id", user,
                                "tariff_id", invoice.get("tariff_id").asLong(), "gauge_id", gauge, "reading_date", date.toString(),
                                "day_kw", meter[0], "night_kw", meter[1], "created_at", date + " 20:00:00"));
                    }
                    long scenario = (id + month.getMonthValue()) % 10;
                    if (scenario == 0) continue;
                    long price = invoice.get("price").asLong();
                    String deadline = invoice.get("deadline").asText();
                    long first = scenario == 1 ? price / 2 : price;
                    send(producer, failure, "payments", id, Map.of("realty_id", id, "user_id", user, "price", first,
                            "invoice_deadline", deadline, "created_at", deadline + " 09:00:00"));
                    if (first < price) send(producer, failure, "payments", id, Map.of("realty_id", id, "user_id", user,
                            "price", price - first, "invoice_deadline", deadline, "created_at", deadline + " 18:00:00"));
                }
                producer.flush();
                if (failure.get() != null) throw failure.get();
                System.out.println("Published " + month);
            }
        }
    }

    /**
     * Отправляет сообщение в топик шарда объекта. Номер шарда в имени топика на единицу больше
     * значения ключа {@code (id - 1) % 3}.
     *
     * @param producer продюсер Kafka
     * @param failure первая ошибка асинхронной отправки в текущем прогоне
     * @param stream префикс топика показаний или платежей
     * @param id идентификатор объекта недвижимости
     * @param values поля сообщения для сериализации в JSON
     * @throws Exception при ошибке сериализации, отправки или обнаружении предыдущего сбоя
     */
    private static void send(KafkaProducer<String, String> producer, AtomicReference<Exception> failure,
                             String stream, long id, Map<String, Object> values) throws Exception {
        if (failure.get() != null) throw failure.get();
        String topic = stream + "_shard" + ((id - 1) % 3 + 1);
        producer.send(new ProducerRecord<>(topic, Long.toString(id), JSON.writeValueAsString(values)),
                (metadata, error) -> { if (error != null) failure.compareAndSet(null, error); });
    }
}
