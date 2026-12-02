"""Prepare ignored local/CI secrets; never replace an existing credential."""

from pathlib import Path
import secrets


def main():
    directory = Path(__file__).resolve().parents[1] / "secrets"
    directory.mkdir(exist_ok=True)
    for filename in (
        "scrape_config_server",
        "scrape_eureka_server",
        "scrape_api_gateway",
        "scrape_member",
        "scrape_group_purchase",
        "scrape_payment",
        "scrape_notification",
        "scrape_pg_mock",
        "operations_alert_write_credential", "operations_alert_read_credential", "grafana_admin_password",
        "postgres_password", "member_password", "group_purchase_password", "payment_password",
        "notification_password", "payment_internal_credential", "notification_internal_credential", "notification_mock_api_credential", "notification_mock_control_credential", "member_internal_credential", "group_purchase_internal_credential",
        "pg_mock_postgres_password", "pg_mock_password", "pg_mock_api_credential", "pg_mock_control_credential",
    ):
        path = directory / filename
        try:
            with path.open("x", encoding="ascii", newline="\n") as stream:
                stream.write(secrets.token_hex(32))
            print(f"Created {path.name}")
        except FileExistsError:
            value = path.read_bytes().rstrip(b"\n")
            if not value or any(c < 32 or c > 126 for c in value):
                raise SystemExit(f"Invalid secret file: {path.name}; existing file preserved")
            print(f"Preserved {path.name}")


if __name__ == "__main__":
    main()
