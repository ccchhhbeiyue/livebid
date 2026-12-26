package com.chaos.livebid.file;

import com.chaos.livebid.api.CurrentUser;
import com.chaos.livebid.api.CurrentUserApi;
import com.chaos.livebid.common.api.CommonResultCode;
import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.common.exception.BusinessException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文件上传端点（2-2）。
 * <p>
 * 【路径约定】后端映射 {@code /files/upload}；前端统一走 {@code /api} 前缀
 * （dev 由 Vite 代理去前缀转发，生产网关同理），对外即 {@code POST /api/files/upload}，
 * 与其它业务接口同一条通道，不另开裸路径。
 * <p>
 * 【鉴权：默认拒绝 + 角色闸门两道】
 * POST /files/upload 不在 JwtAuthFilter 白名单里，匿名请求自动 401；
 * 认证通过后再按角色拦一道：上传是商家上架商品的能力，观众只读（403）。
 * 角色判定复用 CurrentUserApi 契约，不直接读请求属性（与拍品写操作同口径）。
 * <p>
 * 【为什么 file 参数 required=false、空判断放 service】
 * 缺 part 时若让 Spring 直接解析必填的 MultipartFile，抛的是
 * {@code MissingServletRequestPartException} —— 它不在 GlobalExceptionHandler 登记表里，
 * 会落进兜底分支变成 500「系统繁忙」。把"必带"降级为业务校验，
 * 客户端少传字段统一得到 400 + 明确文案，也少登记一个标准异常。
 */
@RestController
@RequestMapping("/files")
public class FileController {

    private final FileStorageService fileStorageService;
    private final CurrentUserApi currentUserApi;

    public FileController(FileStorageService fileStorageService, CurrentUserApi currentUserApi) {
        this.fileStorageService = fileStorageService;
        this.currentUserApi = currentUserApi;
    }

    /**
     * 上传拍品媒体（图片或视频，multipart/form-data，part 名 {@code file}）。
     * <p>
     * 返回 {@code { url, size }}：url 为站内相对地址，可直接用于 {@code <img :src>} /
     * {@code <video :src>} 或存入拍品 {@code goodsImg} / {@code goodsVideo} 字段。
     * 内容校验（魔数白名单）与分型大小上限（图片 5MB / 视频 50MB）在 service；
     * 全局解析上限（50MB）由 spring.servlet.multipart 拦截（见 GlobalExceptionHandler）。
     */
    @PostMapping("/upload")
    public Result<FileUploadVO> upload(@RequestParam(value = "file", required = false) MultipartFile file) {
        CurrentUser user = currentUserApi.require();
        if (user.isAudience()) {
            throw new BusinessException(CommonResultCode.FORBIDDEN, "观众无权上传文件");
        }
        return Result.success(fileStorageService.storeMedia(file));
    }
}
