#!/bin/sh
# Инициализация и запуск Airflow в одном контейнере.
# Порядок важен: сначала база и connections, потом процессы.

set -e

# SimpleAuthManager открывает файл на запись. Копия принадлежит пользователю airflow.
install -m 600 /opt/airflow/passwords.json.template "$AIRFLOW__CORE__SIMPLE_AUTH_MANAGER_PASSWORDS_FILE"

# Миграции базы метаданных (идемпотентно: при перезапуске — no-op).
airflow db migrate

# Connection к ClickHouse «Энергосбыта»: реквизиты живут в Airflow,
# а не в коде DAG. Импорт идемпотентен: существующий connection обновляется.
airflow connections import /opt/airflow/connections.json

# Три процесса Airflow 3: парсер DAG-ов, планировщик и API-сервер (он же UI).
airflow dag-processor &
airflow scheduler &
exec airflow api-server --port 8080 --host 0.0.0.0
