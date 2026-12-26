package com.chaos.livebid.file;

import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 本地媒体存储（2-2）：拍品主图与介绍视频统一落盘为 {@code <dir>/yyyyMM/<uuid>.<ext>}。
 * <p>
 * 【为什么文件名用 UUID 而不是原始文件名】
 * 三防合一：防路径穿越（原始文件名里的 {@code ../} 直接失效，目标路径完全由服务端拼）、
 * 防覆盖（同名上传互不踩踏）、防编码问题（中文/emoji 文件名在不同文件系统与日志里的表现不一）。
 * 原始文件名对展示毫无价值 —— 展示用拍品名，媒体只是一份静态资产。
 * <p>
 * 【为什么按月份分子目录】
 * 单目录无限增长会让目录枚举、备份、清理都变慢；按月切分后单目录文件数有界，
 * 且"清理三个月前的旧图"变成目录级操作。月份取统一时钟（Asia/Shanghai，3-1 时钟对齐）的日期（yyyyMM）。
 * <p>
 * 【为什么类型判定看魔数而不是扩展名 / Content-Type】
 * 两者都由客户端提供、都可伪造：把 login.html 改名成 .jpg 再配 image/jpeg，
 * 若只信名字，上传的 HTML 就能经 /uploads/** 同源访问 —— 这是经典的存储型 XSS 路径。
 * 魔数（文件头固定字节）是内容的第一手事实：图片白名单 JPG / PNG / WEBP / GIF
 * （SVG 可内嵌 script，刻意不收），视频白名单 MP4 / WebM。落盘扩展名取"识别出的真实类型"，
 * 与客户端声明的名字无关。
 * <p>
 * 【为什么大小上限分两层】
 * {@code spring.servlet.multipart.max-file-size} 是全局上限（50MB，按最大的视频放行），
 * 在 multipart 解析阶段拦住超大请求；图片 5MB / 视频 50MB 的分型上限只能在这里
 * 按魔数识别出真实类型后判定 —— 客户端自报的 Content-Type 不可信，
 * 拿它决定上限等于让上传者自己挑规则。
 */
@Slf4j
@Service
public class FileStorageService {

    /**
     * 静态访问前缀。上传响应里的 url 与 {@link UploadConfig} 的资源映射共用这一处常量，
     * 改前缀只动一行，两边不会漂移。
     */
    public static final String URL_PREFIX = "/uploads/";

    /** 图片大小上限 5MB（与前端预检一致）。全局 multipart 上限为 50MB，图片的超限在这里判 */
    private static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024;

    /** 视频大小上限 50MB（与 application.yml max-file-size 对齐） */
    private static final long MAX_VIDEO_BYTES = 50L * 1024 * 1024;

    private static final DateTimeFormatter MONTH_DIR = DateTimeFormatter.ofPattern("yyyyMM");

    /** 落盘根目录（绝对化 + normalize，后续 resolve 子路径天然不越界） */
    private final Path rootDir;

    private final Clock clock;

    public FileStorageService(UploadProperties properties, Clock clock) {
        this.rootDir = Paths.get(properties.dir()).toAbsolutePath().normalize();
        this.clock = clock;
        try {
            Files.createDirectories(rootDir);
        } catch (IOException e) {
            // 启动即失败：目录建不出来，之后每一次上传都会失败，早暴露比运行期 500 好
            throw new IllegalStateException("无法创建上传目录: " + rootDir, e);
        }
        log.info("上传目录就绪: {}", rootDir);
    }

    /**
     * 校验并保存一个媒体文件（图片或视频，按内容魔数识别，不看客户端给的文件名/Content-Type）。
     *
     * @param file multipart 上传的文件（可为 null：请求未带 file 字段）
     * @return 可公开访问的相对地址与字节数
     * @throws BusinessException 文件缺失/为空、内容不在白名单、或超过分型大小上限（400）
     */
    public FileUploadVO storeMedia(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "请选择要上传的文件");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            // 读取 multipart 临时内容失败属于服务端 IO 问题，不是参数错误：交给兜底 500
            throw new IllegalStateException("读取上传文件失败", e);
        }
        DetectedMedia media = detectMedia(bytes);
        if (media == null) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST,
                    "仅支持 JPG / PNG / WEBP / GIF 图片或 MP4 / WebM 视频");
        }
        // 分型大小上限：全局 multipart 上限按视频放行，图片的 5MB 只能按识别出的真实类型判
        if (media.kind() == MediaKind.IMAGE && bytes.length > MAX_IMAGE_BYTES) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "图片不能超过 5MB，请压缩后重试");
        }
        if (media.kind() == MediaKind.VIDEO && bytes.length > MAX_VIDEO_BYTES) {
            throw new BusinessException(CommonResultCode.BAD_REQUEST, "视频不能超过 50MB，请压缩后重试");
        }

        String month = LocalDate.now(clock).format(MONTH_DIR);
        String fileName = UUID.randomUUID().toString().replace("-", "") + "." + media.ext();
        Path targetDir = rootDir.resolve(month);
        Path target = targetDir.resolve(fileName);
        try {
            Files.createDirectories(targetDir);
            Files.write(target, bytes);
        } catch (IOException e) {
            throw new IllegalStateException("写入上传文件失败: " + target, e);
        }

        String relativePath = month + "/" + fileName;
        log.info("媒体已落盘 path={}, kind={}, size={}B", relativePath, media.kind(), bytes.length);
        return new FileUploadVO(URL_PREFIX + relativePath, bytes.length);
    }

    /** 先按图片白名单、再按视频白名单识别；都不是返回 null */
    private static DetectedMedia detectMedia(byte[] b) {
        String imageExt = detectImageExtension(b);
        if (imageExt != null) {
            return new DetectedMedia(MediaKind.IMAGE, imageExt);
        }
        String videoExt = detectVideoExtension(b);
        if (videoExt != null) {
            return new DetectedMedia(MediaKind.VIDEO, videoExt);
        }
        return null;
    }

    /**
     * 按文件头魔数识别图片类型，返回落盘扩展名；不是白名单图片返回 null。
     * <p>
     * 每种格式只认规范里固定不变的签名字节（JPEG 的 SOI 标记、PNG 的 8 字节签名、
     * GIF 的版本头、WEBP 的 RIFF 容器魔数），不做完整解码 —— 目标是挡掉"不是图片"的载荷，
     * 不是替浏览器做图片校验。
     */
    private static String detectImageExtension(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "jpg";
        }
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) {
            return "png";
        }
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                && (b[4] == '7' || b[4] == '9') && b[5] == 'a') {
            return "gif";
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "webp";
        }
        return null;
    }

    /**
     * 按文件头魔数识别视频类型，返回落盘扩展名；不是白名单视频返回 null。
     * <p>
     * - MP4/MOV（ISO BMFF 容器）：首个 box 的类型字段固定在偏移 4-7，恒为 "ftyp"；
     * - WebM（EBML 容器）：头 4 字节固定 EBML 魔数 1A 45 DF A3，且头部 64 字节内带
     *   DocType "webm"（同门的 Matroska 写字样是 "matroska"，浏览器播不了，靠这一项区分）。
     */
    private static String detectVideoExtension(byte[] b) {
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            return "mp4";
        }
        if (b.length >= 8 && (b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45
                && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) {
            int limit = Math.min(b.length - 4, 64);
            for (int i = 4; i <= limit; i++) {
                if (b[i] == 'w' && b[i + 1] == 'e' && b[i + 2] == 'b' && b[i + 3] == 'm') {
                    return "webm";
                }
            }
        }
        return null;
    }

    private enum MediaKind { IMAGE, VIDEO }

    private record DetectedMedia(MediaKind kind, String ext) {
    }
}
