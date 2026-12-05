package org.csu.mypetstore.dto;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 结算临时确认：进结算页时把当时的车（条目、数量、版本、单价）与总额存进 Session。
 * 提交时拿它和数据库当前状态比对——车或价格变了就要求重新确认，不静默按新金额成交。
 * 不锁价、不预占库存。
 */
public record CheckoutDraft(List<DraftLine> lines, BigDecimal totalAmount, LocalDateTime createdAt)
        implements Serializable {

    public static final String SESSION_KEY = "checkoutDraft";

    public record DraftLine(Long itemId, Long productId, int quantity, long version, BigDecimal unitPrice)
            implements Serializable {
    }
}
