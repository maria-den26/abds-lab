.DEFAULT_GOAL := run
DOCKER ?= docker
# Для проекта на диске Windows Docker Desktop монтирует каталоги напрямую.
# Повторное монтирование через /mnt в WSL мешает ClickHouse менять время файлов.
ifdef WSL_DISTRO_NAME
ifneq ($(filter /mnt/%,$(CURDIR)),)
ifneq ($(shell command -v docker.exe 2>/dev/null),)
DOCKER = docker.exe
WINDOWS_BIND = 1
endif
endif
endif
COMPOSE = $(DOCKER) compose --env-file .env.local
.PHONY: run rund stop services gen load setup schema teardown test kafka-schema streamer-start streamer-stop storage-init
storage-init:
	$(COMPOSE) run --rm --no-deps storage-init
run: storage-init
	$(COMPOSE) up -d --build --wait
rund: storage-init
	$(COMPOSE) up --build
stop:
	$(COMPOSE) --profile stream down
services:
	$(COMPOSE) ps
schema:
	$(COMPOSE) run --rm --no-deps app schema
gen:
	$(COMPOSE) run --build --rm --no-deps app gen
load:
	$(COMPOSE) run --rm --no-deps app load
kafka-schema:
	$(COMPOSE) exec -T energosbyt_kafka bash -s < infra/create-topics.sh
	@set -e; for shard in 1 2 3; do \
	  node=$$((2 * shard - 1)); \
	  $(COMPOSE) run --rm --no-deps -e CLICKHOUSE_HOST=ch$$node app kafka-schema $$shard; \
	done
streamer-start:
	$(COMPOSE) up -d --no-deps streamer
streamer-stop:
	$(COMPOSE) stop streamer
setup:
	$(MAKE) schema
	$(MAKE) kafka-schema
	$(MAKE) gen
	$(MAKE) load
teardown: streamer-stop
	$(COMPOSE) run --rm --no-deps app teardown
	$(COMPOSE) exec -T energosbyt_ch1 sh -s < infra/reset-keeper.sh
ifdef WINDOWS_BIND
	$(COMPOSE) stop energosbyt_kafka
	$(COMPOSE) run --rm --no-deps -T --entrypoint sh storage-init -s < infra/reset-windows-kafka.sh
	$(COMPOSE) up -d --wait energosbyt_kafka
else
	$(COMPOSE) exec -T energosbyt_kafka bash -s < infra/reset-topics.sh
endif
test:
	$(COMPOSE) build app

.PHONY: airflow-wait demo-orphan demo-fix
airflow-wait:
	@port=$$(sed -n 's/^AIRFLOW_PORT=//p' .env.local | tr -d '\r'); \
	for attempt in $$(seq 1 60); do \
	  if curl -fsS "http://localhost:$$port/api/v2/monitor/health" >/dev/null 2>&1; then \
	    echo "Airflow готов: http://localhost:$$port"; exit 0; \
	  fi; \
	  sleep 5; \
	done; echo "Airflow не готов через 5 минут" >&2; exit 1

demo-orphan demo-fix:
	$(COMPOSE) exec -T energosbyt_ch1 sh -c 'clickhouse-client --port "$$CLICKHOUSE_PORT" --user "$$CLICKHOUSE_USER" --password "$$CLICKHOUSE_PASSWORD" --database "$$CLICKHOUSE_DATABASE"' < infra/$@.sql
