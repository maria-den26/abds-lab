set -eu
# Топики готовы к приёму контрольных сообщений сразу после setup.
for stream in gauges payments; do
  for shard in 1 2 3; do
    kafka-topics --bootstrap-server localhost:9092 --create --if-not-exists \
      --topic "${stream}_shard${shard}" --partitions 1 --replication-factor 1
  done
done
