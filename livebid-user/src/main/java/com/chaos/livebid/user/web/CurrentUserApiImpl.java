package com.chaos.livebid.user.web;

import com.chaos.livebid.api.CurrentUser;
import com.chaos.livebid.api.CurrentUserApi;
import com.chaos.livebid.user.token.LoginUser;
import org.springframework.stereotype.Component;

/**
 * {@link CurrentUserApi} 的用户域实现：把请求属性里的 {@link LoginUser}
 * 适配成跨域 DTO {@link CurrentUser}。
 * <p>
 * 【为什么实现放在 user 域而不是 api 或 auction】
 * 认证是 user 域的职责（JWT 过滤器在这里把登录人写进请求属性），
 * 解读「当前是谁」自然也该由它提供。api 只立契约、零实现；
 * auction 只消费契约。三方各守其位，依赖方向永远是「业务模块 → api」，不成环。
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