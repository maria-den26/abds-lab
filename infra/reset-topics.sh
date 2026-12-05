set -eu
broker=localhost:9092
# После удаления представлений группы больше не удерживают разделы топиков.
groups=$(kafka-consumer-groups --bootstrap-server "$broker" --list)
topics=$(kafka-topics --bootstrap-server "$broker" --list)
for stream in gauges payments; do
  for shard in 1 2 3; do
    topic=${stream}_shard${shard}
    group=clickhouse_$topic
    if echo "$groups" | grep -Fxq "$group"; then
      kafka-consumer-groups --bootstrap-server "$broker" --delete --group "$group"
    fi
    if echo "$topics" | grep -Fxq "$topic"; then
      kafka-topics --bootstrap-server "$broker" --delete --topic "$topic"
    fi
  done
done
