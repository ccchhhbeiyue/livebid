package com.chaos.livebid.file;

/**
 * 文件上传响应（2-2）：图片与视频共用。
 * <p>
 * {@code url} 是<b>站内相对地址</b>（形如 {@code /uploads/202612/9f3c...a1.jpg}），
 * 前端可直接塞进 {@code <img :src>} / {@code <video :src>}、存入 {@code goods_img} /
 * {@code goods_video} 列：相对地址不带域名，开发（5173 代理）、生产（同源网关）两边通用，
 * 换域名不用洗库。
 *
 * @param url  媒体访问地址（站内相对路径）
 * @param size 落盘字节数
 */
public record FileUploadVO(String url, long size) {
}
