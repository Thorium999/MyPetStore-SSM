package org.csu.mypetstore.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import jakarta.servlet.http.HttpSession;
import org.csu.mypetstore.dto.CartSnapshot;
import org.csu.mypetstore.dto.CheckoutDraft;
import org.csu.mypetstore.dto.OrderSummary;
import org.csu.mypetstore.dto.Receiver;
import org.csu.mypetstore.entity.SalesOrder;
import org.csu.mypetstore.entity.User;
import org.csu.mypetstore.service.*;
import org.csu.mypetstore.session.LoginSession;
import org.csu.mypetstore.session.LoginUser;
import org.csu.mypetstore.support.ParamCheck;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Set;

/**
 * 结算与订单查询。写操作只有"下单"一个，全部细节在 OrderService 的事务里。
 */
@Controller
public class OrderController {

/**
 * 订单列表状态参数：ALL 表示全部，其余是五种合法状态
 */
private static final String STATUS_ALL = "ALL";
private static final Set<String> ORDER_STATUSES = Set.of(
        STATUS_ALL, OrderService.STATUS_PENDING_PAYMENT, OrderService.STATUS_PAID,
        OrderService.STATUS_SHIPPED, OrderService.STATUS_COMPLETED, OrderService.STATUS_CANCELLED);

/**
 * 订单列表每页条数（PRD 第 14 章：商品列表 6，其他列表 10）
 */
private static final int ORDER_PAGE_SIZE = 10;

private final OrderService orderService;
private final CartService cartService;
private final UserService userService;

public OrderController(OrderService orderService, CartService cartService, UserService userService) {
    this.orderService = orderService;
    this.cartService = cartService;
    this.userService = userService;
}

@GetMapping("/checkout")
public String checkout(HttpSession session, Model model, RedirectAttributes redirect) {
    LoginUser user = LoginSession.get(session);
    CartSnapshot cart = cartService.getCart(user.id());
    if (cart.isEmpty())
        return "redirect:/cart";
    
    // 有下架 / 售罄 / 超库存的条目：回购物车处理，不让用户白填一遍收货信息
    if (cart.hasBlockedLine()) {
        redirect.addFlashAttribute("error", "购物车里有已下架、已售罄或超出库存的商品，请先处理");
        return "redirect:/cart";
    }
    
    // orElse("") 已经兜住"用户没填电话"和"电话字段为 null"两种情况，不必再判空
    String phone = userService.findByUsername(user.username())
                              .map(User::getPhone)
                              .orElse("");
    
    // 生成服务端确认快照：提交时用它比对车与价格，变化就要求重新确认
    session.setAttribute(CheckoutDraft.SESSION_KEY, cartService.createDraft(user.id()));
    
    model.addAttribute("cart", cart);
    model.addAttribute("profileName", user.displayName());
    model.addAttribute("profilePhone", phone);
    return "checkout";
}

@PostMapping("/orders")
public String place(@RequestParam(required = false) String receiverName,
                    @RequestParam(required = false) String receiverPhone,
                    @RequestParam(required = false) String receiverAddress,
                    HttpSession session,
                    RedirectAttributes redirect) {
    LoginUser user = LoginSession.get(session);
    
    CheckoutDraft draft = (CheckoutDraft) session.getAttribute(CheckoutDraft.SESSION_KEY);
    String change = cartService.describeChange(draft, cartService.getCart(user.id()));
    if (change != null) {
        session.removeAttribute(CheckoutDraft.SESSION_KEY);
        return backToCheckout(redirect, change, receiverName, receiverPhone, receiverAddress);
    }
    
    try {
        Long orderId = orderService.placeOrder(user.id(),
                                               new Receiver(receiverName, receiverPhone, receiverAddress));
        session.removeAttribute(CheckoutDraft.SESSION_KEY);
        redirect.addFlashAttribute("notice", "订单已创建，请尽快完成支付");
        return "redirect:/orders/" + orderId;
    } catch (OrderException e) {
        return backToCheckout(redirect, e.getMessage(), receiverName, receiverPhone, receiverAddress);
    }
}

/**
 * 失败后回结算页：错误文案与已填的收货信息一起带回，不让用户重填。
 */
private String backToCheckout(RedirectAttributes redirect, String error,
                              String name, String phone, String address) {
    redirect.addFlashAttribute("error", error);
    redirect.addFlashAttribute("receiverName", name);
    redirect.addFlashAttribute("receiverPhone", phone);
    redirect.addFlashAttribute("receiverAddress", address);
    return "redirect:/checkout";
}

@GetMapping("/orders/{id}/payment")
public String paymentPage(@PathVariable Long id, HttpSession session, Model model,
                          RedirectAttributes redirect) {
    LoginUser user = LoginSession.get(session);
    SalesOrder order = orderService.findOwnOrder(user.id(), id)
                                   .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    if (!OrderService.STATUS_PENDING_PAYMENT.equals(order.getStatus())) {
        redirect.addFlashAttribute("error", "该订单当前状态不需要支付");
        return "redirect:/orders/" + id;
    }
    
    model.addAttribute("order", order);
    return "payment";
}

@PostMapping("/orders/{id}/pay")
public String pay(@PathVariable Long id,
                  @RequestParam(required = false, defaultValue = "success") String result,
                  HttpSession session,
                  RedirectAttributes redirect) {
    LoginUser user = LoginSession.get(session);
    boolean success = "success".equalsIgnoreCase(result);
    OrderAction action = orderService.pay(user.id(), id, success);
    redirect.addFlashAttribute(action.success() ? "notice" : "error", action.message());
    return success ? "redirect:/orders/" + id : "redirect:/orders/" + id + "/payment";
}

@PostMapping("/orders/{id}/cancel")
public String cancel(@PathVariable Long id, HttpSession session, RedirectAttributes redirect) {
    LoginUser user = LoginSession.get(session);
    OrderAction action = orderService.cancel(user.id(), id);
    redirect.addFlashAttribute(action.success() ? "notice" : "error", action.message());
    return "redirect:/orders/" + id;
}

@PostMapping("/orders/{id}/confirm")
public String confirmReceipt(@PathVariable Long id, HttpSession session, RedirectAttributes redirect) {
    LoginUser user = LoginSession.get(session);
    OrderAction action = orderService.confirmReceipt(user.id(), id);
    redirect.addFlashAttribute(action.success() ? "notice" : "error", action.message());
    return "redirect:/orders/" + id;
}

@GetMapping("/orders")
public String list(@RequestParam(required = false) String status,
                   @RequestParam(required = false) String orderNo,
                   @RequestParam(required = false) Long page,
                   @RequestParam(required = false) Long pageSize,
                   HttpSession session,
                   Model model) {
    LoginUser user = LoginSession.get(session);
    
    String appliedStatus = ParamCheck.whitelist(status, STATUS_ALL, ORDER_STATUSES,
                                                "订单状态只能是 ALL、PENDING_PAYMENT、PAID、SHIPPED、COMPLETED 或 CANCELLED");
    String appliedOrderNo = ParamCheck.orderNo(orderNo);
    long currentPage = ParamCheck.page(page);
    long currentSize = ParamCheck.pageSize(pageSize, ORDER_PAGE_SIZE);
    
    Page<OrderSummary> result = orderService.pageOrders(user.id(),
                                                        STATUS_ALL.equals(appliedStatus) ? null : appliedStatus,
                                                        appliedOrderNo, currentPage, currentSize);
    
    model.addAttribute("page", result);
    model.addAttribute("status", appliedStatus);
    model.addAttribute("orderNo", appliedOrderNo);
    model.addAttribute("pageSize", result.getSize());
    model.addAttribute("beyondLastPage", result.getPages() > 0 && currentPage > result.getPages());
    return "orders";
}

@GetMapping("/orders/{id}")
public String detail(@PathVariable Long id, HttpSession session, Model model) {
    LoginUser user = LoginSession.get(session);
    SalesOrder order = orderService.findOwnOrder(user.id(), id)
                                   .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    
    model.addAttribute("order", order);
    model.addAttribute("statusLabel", OrderService.statusLabel(order.getStatus()));
    model.addAttribute("items", orderService.findOrderItems(order.getId()));
    return "order";
}

}
