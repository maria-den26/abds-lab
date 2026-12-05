set -eu
# В NTFS нельзя переименовать каталог с открытыми индексами Kafka. Make останавливает
# выделенный брокер до очистки его журнала и заново запускает KRaft с тем же cluster.id.
cd /storage/kafka
if [ ! -f meta.properties ]; then
  test -z "$(ls -A)"
  exit
fi
grep -Fxq "cluster.id=$KAFKA_CLUSTER_ID" meta.properties
for partition in */; do
  case "$partition" in
    gauges_shard[123]-0/|payments_shard[123]-0/|__cluster_metadata-0/|__consumer_offsets-[0-9]*/|gauges_shard[123]-0.*-delete/|payments_shard[123]-0.*-delete/) ;;
    *) echo "Unexpected partition: $partition" >&2; exit 1 ;;
  esac
done
# Обрабатывается только смонтированный журнал этого брокера, включая смещения и метаданные KRaft.
find /storage/kafka -xdev -depth -mindepth 1 -delete
