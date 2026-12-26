package com.chaos.livebid.web;

import com.chaos.livebid.api.CurrentUser;
import com.chaos.livebid.api.CurrentUserApi;
import com.chaos.livebid.auth.token.LoginUser;
import org.springframework.stereotype.Component;

/**
 * {@link CurrentUserApi} 的实现：把请求属性里的 {@link LoginUser}
 * 适配成跨域 DTO {@link CurrentUser}（阶段4 从 livebid-user 迁入 web-support）。
 * <p>
 * 【为什么从 user 域搬到 web-support】
 * 认证职责整体上移：验签与身份头注入在网关，头解析在各服务的 UserHeaderFilter，
 * CurrentUserApi 的语义随之从「用户域实现」变成「Web 公共支撑」。
 * 每个依赖 web-support 的服务（user/room/auction/order/notify/platform/file）
 * 都自动获得这唯一的 CurrentUserApi 实现，不会再出现「某个服务忘了带实现」的缺 Bean。
 * <p>
 * 【为什么委托 CurrentLoginUser 而不自己再读一遍请求属性】
 * 取登录人的逻辑（含匿名判定与 40102 翻译）已在 CurrentLoginUser 里定义且实测过，
 * 这里只做类型适配，不复制第二份会漂移的规则。
 */
@Component
public class CurrentUserApiImpl implements CurrentUserApi {

    @Override
    public CurrentUser require() {
        LoginUser user = CurrentLoginUser.require();
        return new CurrentUser(user.userId(), user.role());
    }
}
