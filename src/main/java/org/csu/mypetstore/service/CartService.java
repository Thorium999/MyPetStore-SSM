package org.csu.mypetstore.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.csu.mypetstore.dto.CartLine;
import org.csu.mypetstore.dto.CartSnapshot;
import org.csu.mypetstore.dto.CheckoutDraft;
import org.csu.mypetstore.entity.CartItem;
import org.csu.mypetstore.entity.Product;
import org.csu.mypetstore.mapper.CartItemMapper;
import org.csu.mypetstore.mapper.ProductMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class CartService {

/**
 * 与 cart_item 的 CHECK 约束一致；单次上限与详情页共用同一个常量，避免两处各写 99
 */
public static final int MIN_QUANTITY = 1;
public static final int MAX_QUANTITY = ProductService.MAX_QUANTITY;

/**
 * 同一购物车最多 20 种 SKU（PRD 6.8）
 */
public static final int MAX_DISTINCT_SKUS = 20;

private final CartItemMapper cartItemMapper;
private final ProductMapper productMapper;

public CartService(CartItemMapper cartItemMapper, ProductMapper productMapper) {
    this.cartItemMapper = cartItemMapper;
    this.productMapper = productMapper;
}

/**
 * 取购物车。一次查出条目、一次批量查商品，避免逐行查库。
 * 每一行都标出"能不能结算"，下架 / 售罄 / 超库存都不静默吞掉。
 */
public CartSnapshot getCart(Long userId) {
    List<CartItem> items = cartItemMapper.selectList(
            Wrappers.<CartItem>lambdaQuery()
                    .eq(CartItem::getUserId, userId)
                    .orderByAsc(CartItem::getId));
    if (items.isEmpty())
        return new CartSnapshot(List.of(), 0, BigDecimal.ZERO);
    
    List<Long> productIds = items.stream().map(CartItem::getProductId).distinct().toList();
    Map<Long, Product> products = productMapper.selectByIds(productIds).stream()
                                               .collect(Collectors.toMap(Product::getId, Function.identity()));
    
    List<CartLine> lines = new ArrayList<>(items.size());
    int itemCount = 0;
    BigDecimal total = BigDecimal.ZERO;
    
    for (CartItem item : items) {
        Product product = products.get(item.getProductId());
        int quantity = item.getQuantity();
        
        boolean onSale = product != null && ProductService.STATUS_ON_SALE.equals(product.getStatus());
        int stock = product == null || product.getStock() == null ? 0 : product.getStock();
        BigDecimal price = product == null ? BigDecimal.ZERO : product.getPrice();
        BigDecimal subtotal = price.multiply(BigDecimal.valueOf(quantity));
        
        String issue = "";
        if (!onSale)
            issue = "已下架";
        else if (stock == 0)
            issue = "已售罄";
        else if (quantity > stock)
            issue = "库存仅 " + stock + " 件";
        
        lines.add(new CartLine(item.getId(), item.getProductId(),
                               product == null ? "（商品已删除）" : product.getName(),
                               product == null ? "" : product.getSku(),
                               product == null ? "" : product.getCoverImage(),
                               price, quantity, item.getVersion() == null ? 0L : item.getVersion(),
                               stock, onSale, subtotal, issue));
        
        itemCount += quantity;
        if (issue.isEmpty())
            total = total.add(subtotal);
    }
    return new CartSnapshot(lines, itemCount, total);
}

/**
 * 加入购物车。已有同商品则累加，累加后仍受「库存上限、99」约束。
 * 返回给用户看的提示文案。
 */
public String addItem(Long userId, Long productId, int quantity) {
    Product product = productMapper.selectById(productId);
    if (product == null || !ProductService.STATUS_ON_SALE.equals(product.getStatus()))
        return "商品不存在或已下架";
    int stock = product.getStock() == null ? 0 : product.getStock();
    if (stock <= 0)
        return "商品已售罄";
    
    int limit = Math.min(stock, MAX_QUANTITY);
    int want = clamp(quantity, limit);
    
    CartItem existing = cartItemMapper.selectOne(
            Wrappers.<CartItem>lambdaQuery()
                    .eq(CartItem::getUserId, userId)
                    .eq(CartItem::getProductId, productId));
    
    if (existing == null) {
        long kinds = cartItemMapper.selectCount(
                Wrappers.<CartItem>lambdaQuery().eq(CartItem::getUserId, userId));
        if (kinds >= MAX_DISTINCT_SKUS)
            return "购物车最多放 " + MAX_DISTINCT_SKUS + " 种商品，请先移除一些";
        
        CartItem item = new CartItem();
        item.setUserId(userId);
        item.setProductId(productId);
        item.setQuantity(want);
        item.setVersion(0L);
        cartItemMapper.insert(item);
        return "已加入购物车";
    }
    
    int merged = Math.min(existing.getQuantity() + want, limit);
    if (merged == existing.getQuantity())
        return "已达到可购上限（" + limit + " 件）";
    
    existing.setQuantity(merged);
    existing.setVersion(existing.getVersion() == null ? 1L : existing.getVersion() + 1);
    cartItemMapper.updateById(existing);
    return "已加入购物车，现有 " + merged + " 件";
}

/**
 * 改数量：按「用户 + 条目 + 旧版本」条件更新，旧页面提交不会覆盖别人刚改的数字。
 * 数量越界自动夹到 1—min(库存, 99)，并如实告诉用户原因。
 */
public String updateQuantity(Long userId, Long itemId, int quantity, Long expectedVersion) {
    CartItem item = findOwnedItem(userId, itemId);
    if (item == null)
        return "购物车条目不存在";
    
    Product product = productMapper.selectById(item.getProductId());
    int stock = product == null || product.getStock() == null ? 0 : product.getStock();
    if (stock <= 0)
        return "该商品已售罄，无法调整数量";
    
    int limit = Math.min(stock, MAX_QUANTITY);
    int applied = clamp(quantity, limit);
    
    var update = Wrappers.<CartItem>lambdaUpdate()
                         .set(CartItem::getQuantity, applied)
                         .setSql("version = version + 1")
                         .eq(CartItem::getId, itemId)
                         .eq(CartItem::getUserId, userId);
    if (expectedVersion != null)
        update.eq(CartItem::getVersion, expectedVersion);
    
    if (cartItemMapper.update(null, update) == 0)
        return "该条目已在其他页面被修改，请刷新后按最新数量重试";
    
    if (applied == quantity)
        return "数量已更新";
    
    // 两种上限要分开说：库存卡住说库存，单次购买上限卡住说 99
    return limit == MAX_QUANTITY ?
           "单次最多购买 " + MAX_QUANTITY + " 件，数量已调整为 " + applied :
           "库存只有 " + stock + " 件，数量已调整为 " + applied;
}

/**
 * 删除一行：同样按旧版本校验。返回给用户看的提示。
 */
public String removeItem(Long userId, Long itemId, Long expectedVersion) {
    var delete = Wrappers.<CartItem>lambdaQuery()
                         .eq(CartItem::getId, itemId)
                         .eq(CartItem::getUserId, userId);
    if (expectedVersion != null)
        delete.eq(CartItem::getVersion, expectedVersion);
    
    if (cartItemMapper.delete(delete) > 0)
        return "已移出购物车";
    
    return findOwnedItem(userId, itemId) == null
           ? "该条目已不存在"
           : "该条目已在其他页面被修改，请刷新后重试";
}

/**
 * 生成结算确认快照（只读当前状态，不锁价、不占库存）。
 */
public CheckoutDraft createDraft(Long userId) {
    CartSnapshot cart = getCart(userId);
    List<CheckoutDraft.DraftLine> lines = cart.lines().stream()
                                              .map(line -> new CheckoutDraft.DraftLine(line.itemId(), line.productId(),
                                                                                       line.quantity(), line.version(), line.price()))
                                              .toList();
    return new CheckoutDraft(lines, cart.totalAmount(), LocalDateTime.now());
}

/**
 * 比对确认快照与当前车。返回 null 表示可以下单，否则返回给用户看的变化说明。
 */
public String describeChange(CheckoutDraft draft, CartSnapshot current) {
    // 先看车本身有没有问题（更可操作），再看确认快照是否还有效
    if (current.lines().isEmpty())
        return "购物车已空，无法下单";
    if (current.hasBlockedLine())
        return "购物车里有已下架、已售罄或超出库存的商品，请先处理";
    if (draft == null)
        return "结算信息已失效（会话可能过期），请重新确认订单";
    
    Map<Long, CheckoutDraft.DraftLine> expected = draft.lines().stream()
                                                       .collect(Collectors.toMap(CheckoutDraft.DraftLine::itemId, Function.identity()));
    
    if (expected.size() != current.lines().size())
        return "购物车内容已变化（条数不同），请重新确认订单";
    
    for (CartLine line : current.lines()) {
        CheckoutDraft.DraftLine before = expected.get(line.itemId());
        if (before == null)
            return "购物车内容已变化（有新增条目），请重新确认订单";
        if (before.quantity() != line.quantity())
            return "「" + line.name() + "」的数量已变化，请重新确认订单";
        if (before.unitPrice().compareTo(line.price()) != 0)
            return "「" + line.name() + "」的价格已变化，请重新确认订单";
    }
    
    if (draft.totalAmount().compareTo(current.totalAmount()) != 0)
        return "订单金额已变化，请重新确认订单";
    
    return null;
}

/**
 * 头部徽标用：所有行的数量之和。
 */
public int countItems(Long userId) {
    return cartItemMapper.selectList(Wrappers.<CartItem>lambdaQuery()
                                             .eq(CartItem::getUserId, userId))
                         .stream()
                         .mapToInt(item -> item.getQuantity() == null ? 0 :
                                           item.getQuantity())
                         .sum();
}

private CartItem findOwnedItem(Long userId, Long itemId) {
    return cartItemMapper.selectOne(Wrappers.<CartItem>lambdaQuery()
                                            .eq(CartItem::getId, itemId)
                                            .eq(CartItem::getUserId, userId));
}

private int clamp(int quantity, int limit) {
    return Math.min(Math.max(quantity, MIN_QUANTITY), limit);
}

}
