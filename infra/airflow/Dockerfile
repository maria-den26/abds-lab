# Образ и версия HTTP-драйвера ClickHouse из практики №7.
FROM apache/airflow:3.1.0

USER airflow
RUN pip install --no-cache-dir "clickhouse-connect==0.8.8"

USER root
COPY entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh
USER airflow

ENTRYPOINT ["/entrypoint.sh"]
