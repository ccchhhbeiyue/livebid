package com.chaos.livebid.auction.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 金额在「元(BigDecimal)」与「分(long)」之间的换算——整个 auction 域唯一的一处。
 * <p>
 * 【为什么要有这个边界工具】
 * DB 与对外契约用元（BigDecimal，对应 DECIMAL(12,2)），而进入 Redis/Lua 的比价必须用
 * <b>整数分</b>：Lua 的 number 是 IEEE754 double，直接用元做 {@code bid >= price + step}
 * 会在边界误判（0.1 + 0.2 ≠ 0.3）。整数分在 2^53 内被 double 精确表示，零误差。
 * <p>
 * 换算只应发生在这一处，避免 {@code movePointRight/Left} 散落各处、各自把 scale 写错——
 * 金额算错是资损，不是普通 bug。
 */
public final class MoneyUtils {

    private MoneyUtils() {
    }

    /**
     * 元 → 分。
     * {@code movePointRight(2)} 后必须正好是整数；若还有小数，说明传入金额超过了 2 位小数，
     * {@code longValueExact()} 会抛 {@link ArithmeticException} 而非静默截断
     * （接口层已用 {@code @Digits(fraction = 2)} 拦住，这里是最后一道防线）。
     */
    public static long toFen(BigDecimal yuan) {
        return yuan.movePointRight(2).longValueExact();
    }

    /**
     * 分 → 元，固定 2 位小数与 DECIMAL(12,2) 对齐。
     * {@code RoundingMode.UNNECESSARY}：断言这里绝不需要舍入，一旦需要就抛异常暴露问题，
     * 而不是悄悄四舍五入改掉金额。
     */
    public static BigDecimal toYuan(long fen) {
        return BigDecimal.valueOf(fen).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY);
    }
}
