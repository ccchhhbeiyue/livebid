package com.chaos.livebid.auction.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 出价成功的响应（b2）。
 * <p>
 * 【为什么要单独一个响应类型，而不是返回 BidRecord 实体】
 * 流水实体含 userId、requestId、prevPrice、serverTime 等内部字段，直接回给客户端既泄露
 * 他人出价信息、又把持久化结构焊进接口契约。出价成功客户端真正关心的只有三件事：
 * 现在的最高价是多少（刷新展示）、这件拍品已经被出价多少次（热度）、还剩多久结束（倒计时）。
 * <p>
 * 【为什么是 record】响应只读、无行为，record 天然不可变，组件名即 JSON 属性名。
 *
 * @param currentPrice 出价后的当前最高价（元）
 * @param bidCount     累计有效出价次数
 * @param endTime      本次出价后的结束时刻（2-1 起每手有效出价重置为 now+静默+确认）。
 *                     前端必须按它刷新倒计时（并据此推算确认期开始时刻 = endTime - confirmWindow）
 */
public record BidResultVO(BigDecimal currentPrice,
                          Integer bidCount,
                          @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss.SSS") LocalDateTime endTime) {
}
