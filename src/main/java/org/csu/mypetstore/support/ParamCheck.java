package org.csu.mypetstore.support;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Locale;
import java.util.Set;

/**
 * 查询参数校验（PRD 第 14 章统一口径）。
 * 规则集中在这里，避免每个控制器各写一套，也保證错误码一致：非法参数一律 400。
 */
public final class ParamCheck {

    /** 商品名称关键词上限 */
    public static final int MAX_KEYWORD = 120;

    /** 订单号上限 */
    public static final int MAX_ORDER_NO = 40;

    /** 列表页大小上限（含首页以外的其他列表） */
    public static final int MAX_PAGE_SIZE = 50;

    private ParamCheck() {
    }

    /** 页码缺省 1；小于 1 的整数归一为 1；格式问题由 Spring 的类型转换直接 400。 */
    public static long page(Long raw) {
        if (raw == null || raw < 1) {
            return 1;
        }
        return raw;
    }

    /** 页大小缺省取 defaultSize，只允许 1—50。 */
    public static long pageSize(Long raw, int defaultSize) {
        if (raw == null) {
            return defaultSize;
        }
        if (raw < 1 || raw > MAX_PAGE_SIZE) {
            throw badRequest("每页条数只能是 1—" + MAX_PAGE_SIZE + " 的整数");
        }
        return raw;
    }

    /** 关键词去首尾空白，超长报错而不是静默截断。 */
    public static String keyword(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.length() > MAX_KEYWORD) {
            throw badRequest("搜索关键词不能超过 " + MAX_KEYWORD + " 个字符");
        }
        return value;
    }

    /** 订单号：去首尾空白，最长 40，按完整值精确匹配。 */
    public static String orderNo(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.length() > MAX_ORDER_NO) {
            throw badRequest("订单号不能超过 " + MAX_ORDER_NO + " 个字符");
        }
        return value;
    }

    /** 白名单取值：缺省或空用 defaultValue，大小写不敏感，其余一律 400。 */
    public static String whitelist(String raw, String defaultValue, Set<String> allowed, String message) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(value)) {
            throw badRequest(message);
        }
        return value;
    }

    public static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    public static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }
}
