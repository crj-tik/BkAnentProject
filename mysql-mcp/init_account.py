"""Provision a dedicated account without touching business data."""

import argparse
import os
from contextlib import closing

import mysql.connector

from config import allowed_databases, required


def grant_names(cursor, databases):
    # 缺库时不能留下半初始化账号。
    for database in databases:
        cursor.execute("SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = %s", (database,))
        if cursor.fetchone() != (database,):
            raise ValueError(f"Database {database} does not exist; initialize it before enabling MCP")
    cursor.execute("SELECT @@GLOBAL.partial_revokes")
    partial_revokes = cursor.fetchone()[0]
    # 关闭 partial_revokes 时，库级授权中的下划线是通配符。
    return tuple(db if partial_revokes else db.replace("_", r"\_") for db in databases)


def grant_readonly(cursor, names):
    for name in names:
        cursor.execute(
            "SET @mcp_grant_sql = CONCAT('GRANT SELECT, SHOW VIEW ON `', %s, '`.* TO ''mcp_ro''@''%''')",
            (name,))
        cursor.execute("PREPARE mcp_grant_stmt FROM @mcp_grant_sql")
        cursor.execute("EXECUTE mcp_grant_stmt")
        cursor.execute("DEALLOCATE PREPARE mcp_grant_stmt")


def provision(connection, databases: tuple[str, ...], password: str):
    with closing(connection.cursor()) as cursor:
        names = grant_names(cursor, databases)
        cursor.execute("CREATE USER IF NOT EXISTS 'mcp_ro'@'%' IDENTIFIED BY %s", (password,))
        cursor.execute("ALTER USER 'mcp_ro'@'%' IDENTIFIED BY %s WITH MAX_USER_CONNECTIONS 10", (password,))
        cursor.execute("REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'mcp_ro'@'%'")
        grant_readonly(cursor, names)


def create_or_verify(connection, databases, password, login):
    with closing(connection.cursor()) as cursor:
        # 同一 MySQL 上的重复任务必须串行。连接退出时 MySQL 自动释放命名锁。
        cursor.execute("SELECT GET_LOCK('bk.mysql-mcp.init.mcp_ro', 10)")
        if cursor.fetchone() != (1,):
            raise ValueError("Another mcp_ro initializer is active")
        names = grant_names(cursor, databases)
        cursor.execute("SELECT @@GLOBAL.mandatory_roles")
        if cursor.fetchone()[0]:
            raise ValueError("Mandatory roles require manual privilege review")
        cursor.execute("SELECT Host, account_locked, password_expired, max_user_connections "
                       "FROM mysql.user WHERE User = 'mcp_ro'")
        identities = cursor.fetchall()
        if identities and identities != [("%", "N", "N", 10)]:
            raise ValueError("Unexpected mcp_ro identity or account limits; left unchanged")
        if not identities:
            # 不用 IF NOT EXISTS：若此刻其他管理员先建了同名账号，必须停止，不可接管。
            cursor.execute("CREATE USER 'mcp_ro'@'%' IDENTIFIED BY %s WITH MAX_USER_CONNECTIONS 10", (password,))
            grant_readonly(cursor, names)

        # 精确比较完整授权，额外的角色、表权限、通配范围和转授权一律不接受。
        cursor.execute("SHOW GRANTS FOR 'mcp_ro'@'%'")
        expected = {"GRANT USAGE ON *.* TO `mcp_ro`@`%`"} | {
            f"GRANT SELECT, SHOW VIEW ON `{name}`.* TO `mcp_ro`@`%`" for name in names}
        if {row[0] for row in cursor.fetchall()} != expected:
            raise ValueError("mcp_ro grants differ from the requested allowlist; manual review required")
        # 用现有口令真实登录并确认匹配的 MySQL 身份，不读哈希，不通过改密来核验。
        with closing(login()) as readonly, closing(readonly.cursor()) as probe:
            probe.execute("SELECT CURRENT_USER()")
            if probe.fetchone() != ("mcp_ro@%",):
                raise ValueError("Unexpected effective mcp_ro identity")
        return "verified existing (unchanged)" if identities else "created and verified"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--create-or-verify", action="store_true")
    args = parser.parse_args()
    databases = allowed_databases()
    password = required("MYSQL_MCP_PASSWORD")
    options = dict(host=os.environ.get("MYSQL_HOST", "mysql"), port=int(os.environ.get("MYSQL_PORT", "3306")),
                   connection_timeout=5, use_pure=True)
    with closing(mysql.connector.connect(**options, user="root", password=required("MYSQL_PASSWORD"))) as connection:
        if args.create_or_verify:
            status = create_or_verify(connection, databases, password,
                                      lambda: mysql.connector.connect(**options, user="mcp_ro", password=password))
        else:
            provision(connection, databases, password)
            status = "ready"
    print(f"Read-only mcp_ro account: {status} ({len(databases)} schemas)")


if __name__ == "__main__":
    main()
