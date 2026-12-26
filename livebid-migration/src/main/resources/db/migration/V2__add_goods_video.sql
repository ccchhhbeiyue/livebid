-- ============================================================================
-- V2  拍品视频列（2-2 扩展）
--
-- 背景：2-2 图片上传落地后，挂拍品除主图外还可选配一段介绍视频（MP4 / WebM）。
-- 与 goods_img 同构：存上传接口返回的站内相对地址（/uploads/yyyyMM/<uuid>.<ext>），
-- 列宽同为 255；NULL 表示该拍品未上传视频。
--
-- 为什么追加 V2 而不是改 V1：已执行的 Flyway 脚本不可修改
-- （validate-on-migrate 会校验 checksum），schema 演进只能追加新版本。
-- ============================================================================
ALTER TABLE auction_goods
    ADD COLUMN goods_video VARCHAR(255) DEFAULT NULL COMMENT '拍品视频URL' AFTER goods_img;
