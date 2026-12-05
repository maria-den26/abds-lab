package ru.energosbyt;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Команды создания схемы, генерации CSV, загрузки данных и очистки таблиц.
 */
public final class DataTools {
    /** Список таблиц для загрузки из CSV; измерения загружаются раньше ссылающихся на них фактов. */
    public static final List<String> TABLES = List.of("dim_realty", "dim_gauges", "dim_tariffs", "dim_users",
            "fact_gauge_bindings", "fact_invoice");
    private DataTools() { }
    /**
     * Запускает подготовку схемы, обработку данных, публикацию в Kafka или проверку готовности API.
     * Перед загрузкой проверяются наличие всех CSV и пустота всех таблиц. При сбое уже вставленные строки не
     * откатываются; повторная загрузка требует очистки.
     * Команда очистки удаляет базу кластера вместе с таблицами и представлениями.
     *
     * @param args имя команды; второй аргумент задаёт каталог для gen/load или номер шарда для kafka-schema
     * @throws Exception при ошибке файловой системы, HTTP или выполнения SQL
     */
    public static void run(String[] args) throws Exception {
        long start = System.nanoTime();
        if (args[0].equals("ping")) {
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + ClickHouse.required("APP_PORT") + "/ping")).timeout(java.time.Duration.ofSeconds(2)).GET().build();
            var response = java.net.http.HttpClient.newHttpClient().send(request, java.net.http.HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 200) throw new IllegalStateException("Application not ready");
        } else if (args[0].equals("stream")) {
            Streamer.run();
        } else if (args[0].equals("gen")) {
            DataGenerator.generate(args.length > 1 ? Path.of(args[1]) : Path.of("/data"));
        } else {
            ClickHouse ch = new ClickHouse();
            switch (args[0]) {
                case "schema", "kafka-schema" -> {
                    String resource = args[0].equals("schema") ? "/schema.sql" : "/kafka.sql";
                    try (var stream = DataTools.class.getResourceAsStream(resource)) {
                        if (stream == null) throw new IllegalStateException("Missing " + resource);
                        String sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8).replace("{{database}}", ch.database());
                        if (args[0].equals("kafka-schema")) {
                            int shard = Integer.parseInt(args[1]);
                            sql = sql.replace("{{shard}}", String.valueOf(shard))
                                    .replace("{{broker}}", ClickHouse.required("KAFKA_INTERNAL"));
                        }
                        for (String statement : sql.split(";")) if (!statement.isBlank()) ch.system(statement);
                    }
                }
                case "load" -> {
                    Path directory = args.length > 1 ? Path.of(args[1]) : Path.of("/data");
                    for (String table : TABLES) {
                        if (!Files.isRegularFile(directory.resolve(table + ".csv"))) throw new IllegalStateException("Missing CSV: " + table);
                        long count = ch.rows("SELECT count() AS n FROM " + table + "_dist", Map.of()).get(0).get("n").asLong();
                        if (count != 0) throw new IllegalStateException("Load requires empty tables. Run make teardown and make setup; nonempty: " + table);
                    }
                    for (String table : TABLES) {
                        ch.load(table + "_dist", directory.resolve(table + ".csv"));
                        System.out.println("Loaded " + table);
                    }
                }
                case "teardown" -> {
                    ch.system("DROP DATABASE IF EXISTS " + ch.database() + " ON CLUSTER energosbyt SYNC");
                }
                default -> throw new IllegalArgumentException("Commands: schema, kafka-schema, gen, load, stream, teardown, ping");
            }
        }
        System.out.printf("%s completed in %.2f s%n", args[0], (System.nanoTime() - start) / 1e9);
    }
}
