-- ============================================================================
-- 开发期重置脚本（不是 Flyway 迁移脚本！）
--
-- 位置为什么在 sql/ 而不是 src/main/resources/db/migration/：
--   Flyway 只扫 classpath:db/migration。放在它之外 = 不会被自动执行、不会进 jar、
--   不会被记入 flyway_schema_history。
--   这条边界很重要：清库脚本一旦混进迁移目录，别人执行迁移时会连带把你的开发库删掉。
--
-- 什么时候执行：
--   仅当本地开发库结构与新模型不匹配时手动执行一次，然后正常启动应用，
--   由 Flyway 建出干净的 V1 结构。
--
-- 为什么 V1 的 IF NOT EXISTS 在这里是有害的（重点）：
--   MySQL 遇到 "表已存在" 只产生 warning，不报错。Flyway 会认为迁移成功，
--   但那张旧表的结构还是老的 —— 于是出现"应用能启动、MyBatis 一 INSERT 就
--   Unknown column" 的错位。这类故障难查，因为报错点和根因隔了几层调用。
--   结论：迁移语义上"假设 schema 为空"，执行前必须确保它确实为空。
--
-- ⚠️ 生产环境绝对禁止这种 DROP。生产只做增量迁移（V2/V3 用 ALTER 加列、回填、再删旧列）。
-- ============================================================================

DROP TABLE IF EXISTS auction_order;
DROP TABLE IF EXISTS bid_record;
DROP TABLE IF EXISTS auction_goods;
DROP TABLE IF EXISTS live_room;
DROP TABLE IF EXISTS user_account;

-- 迁移历史表也要一起清掉，否则 Flyway 认为 V1 已执行过、跳过建表。
-- **为什么最后一条 DROP 的是 user 而前面没有它：**
--   旧模型有一张 user 表，新模型改名为 user_account（避开 MySQL 保留字歧义）。
--   本脚本是按新模型的 5 个表名写的，照原样执行会漏掉 user ——
--   它不会被 Flyway 重建，也不会有任何代码引用它，于是永久躺在库里：
--   下次 dump 结构时多一张表，别人看 schema 会以为它是现役模型的一部分，
--   甚至照着它写出新的 JOIN。
--   教训：**重命名表不等于删除旧表**，迁移必须显式处理"上一个名字"。
--   生产环境里这条对应一支 V_n 迁移脚本：确认无引用后 DROP TABLE user。
--   读这份脚本时也要养成习惯：拿它和 SHOW TABLES 的实际输出对一遍，
--   而不是假定"列了当前所有表名"。
DROP TABLE IF EXISTS flyway_schema_history;

-- 旧模型遗留表（不属于 V1 的 5 张表，但本地库里可能存在）
DROP TABLE IF EXISTS `user`;
