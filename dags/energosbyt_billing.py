"""Ежемесячная витрина собираемости платежей «ЭнергоСбыта»."""

from contextlib import closing
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

import clickhouse_connect
from airflow.exceptions import AirflowException
from airflow.sdk import dag, get_current_context, task
from airflow.sdk.bases.hook import BaseHook

CONN_ID = "energosbyt_ch"
TIMEZONE = ZoneInfo("Europe/Moscow")

# Один и тот же отбор для подсчёта сирот и записи в карантин.
ORPHANS = """
    FROM fact_payments_dist AS p
    GLOBAL LEFT ANTI JOIN fact_invoice_dist AS i
        ON p.realty_id = i.realty_id AND p.invoice_deadline = i.deadline
    WHERE toStartOfMonth(subtractMonths(p.invoice_deadline, 1)) = {month:Date}
"""


def ch_client():
    """Создаёт HTTP-клиент по подключению из Airflow."""
    conn = BaseHook.get_connection(CONN_ID)
    if conn.host is None or conn.port is None:
        raise AirflowException(f"В подключении {CONN_ID} не задан хост или порт")
    return clickhouse_connect.get_client(
        host=conn.host,
        port=conn.port,
        username=conn.login,
        password=conn.password or "",
        database=conn.schema,
    )


@dag(
    dag_id="energosbyt_billing",
    description="Собираемость платежей за месяц и карантин платежей без счёта",
    schedule="0 3 11 * *",
    start_date=datetime(2023, 11, 1, tzinfo=TIMEZONE),
    catchup=False,
    max_active_runs=1,
    default_args={"retries": 2, "retry_delay": timedelta(seconds=15)},
)
def energosbyt_billing():

    @task
    def refresh_billing_month() -> str:
        """Пересобирает только месяц начала интервала прогона."""
        start = get_current_context()["data_interval_start"].astimezone(TIMEZONE)
        month = start.date().replace(day=1)
        with closing(ch_client()) as client:
            client.command(
                "ALTER TABLE mart_billing ON CLUSTER energosbyt "
                f"DROP PARTITION {month:%Y%m} SETTINGS alter_sync = 2"
            )
            # Объединяем частичные оплаты до JOIN, чтобы не умножить начисление.
            client.command("""
                INSERT INTO mart_billing_dist
                SETTINGS insert_distributed_sync = 1, insert_quorum = 2
                SELECT {month:Date}, i.realty_id, d.address,
                       sum(i.price) AS charged, sum(p.amount) AS paid,
                       toInt64(charged) - toInt64(paid) AS debt
                FROM fact_invoice_dist AS i
                GLOBAL LEFT JOIN (
                    SELECT realty_id, invoice_deadline, sum(price) AS amount
                    FROM fact_payments_dist
                    WHERE toStartOfMonth(subtractMonths(invoice_deadline, 1)) = {month:Date}
                    GROUP BY realty_id, invoice_deadline
                ) AS p ON i.realty_id = p.realty_id AND i.deadline = p.invoice_deadline
                GLOBAL LEFT JOIN dim_realty_dist AS d ON d.id = i.realty_id
                WHERE toStartOfMonth(subtractMonths(i.deadline, 1)) = {month:Date}
                GROUP BY i.realty_id, d.address
            """, parameters={"month": month})
        return month.isoformat()

    @task
    def validate_billing(month) -> dict:
        """Проверяет начисления и передаёт число платежей без счёта в XCom."""
        params = {"month": month}
        with closing(ch_client()) as client:
            rows, charged, paid = client.query(
                "SELECT count(), sum(charged), sum(paid) FROM mart_billing_dist "
                "WHERE billing_month = {month:Date}", parameters=params
            ).first_row
            invoices, total = client.query(
                "SELECT count(), sum(price) FROM fact_invoice_dist "
                "WHERE toStartOfMonth(subtractMonths(deadline, 1)) = {month:Date}",
                parameters=params,
            ).first_row
            if rows != invoices or charged != total:
                raise AirflowException(
                    f"Месяц {month}, витрина: строк {rows}, начислено {charged}, "
                    f"факт: счетов {invoices}, начислено {total}"
                )
            orphans = client.query("SELECT count() " + ORPHANS, parameters=params).first_row[0]
        return {"month": month, "charged": charged, "paid": paid, "orphans": orphans}

    @task.branch
    def pick_path(report):
        return "quarantine" if report["orphans"] else "publish"

    @task
    def quarantine(report):
        """Сохраняет платежи без счёта для разбора."""
        with closing(ch_client()) as client:
            client.command(
                "INSERT INTO bad_payments_dist "
                "SETTINGS insert_distributed_sync = 1, insert_quorum = 2 "
                "SELECT p.realty_id, p.user_id, p.price, p.invoice_deadline, p.created_at, now() "
                + ORPHANS, parameters={"month": report["month"]}
            )
        return report

    @task
    def publish(report):
        print(f"Витрина месяца {report['month']} опубликована")
        return report

    @task(trigger_rule="none_failed_min_one_success")
    def summary(quarantined, published):
        report = quarantined or published
        print(
            f"Месяц {report['month']}, начислено {report['charged']} коп., "
            f"собрано {report['paid']} коп., платежей без счёта {report['orphans']}"
        )

    report = validate_billing(refresh_billing_month())
    quarantined = quarantine(report)
    published = publish(report)
    pick_path(report) >> [quarantined, published]
    summary(quarantined, published)


energosbyt_billing()
