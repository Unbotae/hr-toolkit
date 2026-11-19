# MySQL 对象源码的可选只读接口

MySQL 8.0.37 已纳入本机实验。常规关系分析使用原生字典。客户 DBA 可以为需要查看存储过程、函数和触发器正文的库单独开通下述接口。工具箱使用节点已登记的关系读取账号，通过固定存储过程读取。界面沿用数据库关系页的「查看源码」，仍要求应用入口授权及二级密码。

每个目标库对应一个 DBA 管理的接口库。下文以业务库 `Hr_Scope`、接口库 `Hr_Metadata` 和现有关系读取账号 `relations_reader@127.0.0.1` 为例。部署前将库名、定义者和授权账号替换成现场的准确值。在 MySQL 8.0 中，定义者需要 `SHOW_ROUTINE` 才能读取其他所有者的例程正文。将该权限授予专用的锁定登录账号，限定存储过程中的库名，并把触发器字典权限只授到明确批准的表。关系读取账号只追加目标过程的 `EXECUTE`。

```sql
CREATE DATABASE Hr_Metadata;
CREATE USER 'hr_meta_definer'@'localhost' ACCOUNT LOCK;
GRANT SHOW_ROUTINE ON *.* TO 'hr_meta_definer'@'localhost';
GRANT TRIGGER ON Hr_Scope.parent TO 'hr_meta_definer'@'localhost';

DELIMITER $$
CREATE DEFINER='hr_meta_definer'@'localhost'
PROCEDURE Hr_Metadata.hr_toolkit_read_object(
    IN p_name VARCHAR(64) CHARACTER SET utf8mb4,
    IN p_kind VARCHAR(16) CHARACTER SET ascii
)
SQL SECURITY DEFINER
READS SQL DATA
BEGIN
    SELECT * FROM (
        SELECT ROUTINE_SCHEMA AS database_name, ROUTINE_NAME AS object_name,
               ROUTINE_TYPE AS object_kind, NULL AS table_name,
               NULL AS event_name, NULL AS event_timing,
               CASE WHEN p_name IS NOT NULL THEN LEFT(ROUTINE_DEFINITION, 262145) END AS body
          FROM INFORMATION_SCHEMA.ROUTINES
         WHERE BINARY ROUTINE_SCHEMA = BINARY 'Hr_Scope' AND ROUTINE_DEFINITION IS NOT NULL
           AND (p_name IS NULL OR (BINARY ROUTINE_NAME = BINARY p_name AND BINARY ROUTINE_TYPE = BINARY p_kind))
        UNION ALL
        SELECT TRIGGER_SCHEMA, TRIGGER_NAME, 'TRIGGER', EVENT_OBJECT_TABLE,
               EVENT_MANIPULATION, ACTION_TIMING,
               CASE WHEN p_name IS NOT NULL THEN LEFT(ACTION_STATEMENT, 262145) END
          FROM INFORMATION_SCHEMA.TRIGGERS
         WHERE BINARY TRIGGER_SCHEMA = BINARY 'Hr_Scope'
           AND BINARY EVENT_OBJECT_SCHEMA = BINARY 'Hr_Scope' AND ACTION_STATEMENT IS NOT NULL
           AND (p_name IS NULL OR (BINARY TRIGGER_NAME = BINARY p_name AND BINARY p_kind = BINARY 'TRIGGER'))
    ) AS scoped_objects
    ORDER BY BINARY object_name, BINARY object_kind
    LIMIT 5001;
END$$
DELIMITER ;

GRANT EXECUTE ON PROCEDURE Hr_Metadata.hr_toolkit_read_object TO 'hr_meta_definer'@'localhost';
GRANT EXECUTE ON PROCEDURE Hr_Metadata.hr_toolkit_read_object TO 'relations_reader'@'127.0.0.1';
```

过程输入是对象名与类型。对象清单调用使用两个 NULL，只返回名称、类型和触发器挂接信息。正文调用只返回当前库内与对象名、类型精确匹配的数据，工具箱还会核对返回的库名、对象名和类型。返回正文取自 MySQL 原生元数据，适合阅读与排查。正文显示采用分段，超过读取上限会提示。

在节点私有目标文件的 MySQL 条目中加入 `mysqlSourceCatalog: Hr_Metadata`，并提升目标清单修订号。按部署手册重新导出、登记执行清单和应用关联，注册 `RELATIONS_SOURCE`，然后重启维护节点。网页在既有权限允许且关联修订号匹配时显示源码入口。可用读取账号确认下列两种查询后在网页验收。

```sql
CALL Hr_Metadata.hr_toolkit_read_object(NULL, NULL);
CALL Hr_Metadata.hr_toolkit_read_object('routine_name', 'PROCEDURE');
```

如需停用，DBA 可以立即撤销关系读取账号在该过程上的 `EXECUTE`。随后移除 `mysqlSourceCatalog`，重新发布下一版清单并移除应用关联中的 `RELATIONS_SOURCE`。涉及多个业务库时分别配置接口库和授权。
