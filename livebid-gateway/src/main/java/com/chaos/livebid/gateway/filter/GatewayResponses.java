package com.chaos.livebid.gateway.filter;

import com.chaos.livebid.common.api.Result;
import com.chaos.livebid.common.api.ResultCode;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * 网关统一错误响应写出工具（阶段4）。
 * <p>
 * GatewayAuthWebFilter 的鉴权拒绝与 NotFoundFallbackGlobalFilter 的兜底 404
 * 需要写出完全同构的 JSON（{"code":..,"data":null,"msg":..}），抽到一处避免两份实现漂移。
 */
final class GatewayResponses {

    private GatewayResponses() {
    }

    /**
     * 写统一响应体。HTTP 状态由业务码推导（ResultCode 默认方法：code / 100），
     * 40102 → 401、40302 → 403、40400 → 404。
     * WebFlux 响应式写回：body 序列化成字节包进 DataBuffer，交给 writeWith。
     */
    static Mono<Void> writeError(ServerWebExchange exchange, ResultCode resultCode, JsonMapper jsonMapper) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.valueOf(resultCode.getHttpStatus()));
        response.getHeaders().setContentType(MediaType.parseMediaType("application/json;charset=UTF-8"));
        byte[] body = jsonMapper.writeValueAsBytes(Result.error(resultCode));
        response.getHeaders().setContentLength(body.length);
        DataBuffer buffer = response.bufferFactory().wrap(body);
        return response.writeWith(Mono.just(buffer));
    }
}
