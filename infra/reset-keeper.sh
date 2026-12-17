set -eu
keeper() {
  clickhouse-keeper-client --host energosbyt_keeper1 --port 9181 --no-confirmation --query "$1"
}
# Данные таблиц уже удалены через DROP ... SYNC. Очищаем пустые каталоги шардов.
for shard in 1 2 3; do
  path=/clickhouse/tables/$shard
  if [ "$(keeper "exists $path")" = 1 ]; then keeper "rm $path"; fi
done
if [ "$(keeper 'exists /clickhouse/tables')" = 1 ]; then keeper 'rm /clickhouse/tables'; fi
# Кворум выделен этому кластеру. Сессии и служебный узел самой очереди остаются активны.
queue=/clickhouse/task_queue/ddl
for entry in $(keeper "ls $queue"); do
  case "$entry" in
    query-*) keeper "rmr $queue/$entry 1000" ;;
  esac
done
