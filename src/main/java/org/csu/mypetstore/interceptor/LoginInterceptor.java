package org.csu.mypetstore.interceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.csu.mypetstore.entity.User;
import org.csu.mypetstore.service.UserService;
import org.csu.mypetstore.session.LoginSession;
import org.csu.mypetstore.session.LoginUser;
import org.csu.mypetstore.session.PendingCartAdd;
import org.jspecify.annotations.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 需要登录才能访问的路径统一在这里拦。
 * 未登录时把"想干什么"记在 Session 里（POST /cart 的加购意图），再带去登录页。
 */
@Component
public class LoginInterceptor implements HandlerInterceptor {

private static final String SIGNON = "/signon?returnUrl=";

private final UserService userService;

public LoginInterceptor(UserService userService) {
    this.userService = userService;
}

@Override
public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
                         @NonNull Object handler)
throws IOException {
    HttpSession session = request.getSession();
    if (LoginSession.isLoggedIn(session) && isActiveCustomer(session))
        return true;

    // 账号在别处被禁用或降权：会话里的身份立即作废，重新登录（PRD 2.3 / AC-07）
    session.removeAttribute(LoginSession.KEY);
    
    String target = rememberIntentAndPickTarget(request, session);
    String encoded = URLEncoder.encode(target, StandardCharsets.UTF_8);
    response.sendRedirect(request.getContextPath() + SIGNON + encoded);
    return false;
}

/** 会话里的人是"现在还启用着的普通用户"才算数，角色与状态都回库里核对。 */
private boolean isActiveCustomer(HttpSession session) {
    Long userId = LoginSession.get(session).id();
    return userService.findById(userId)
                      .filter(user -> "ENABLED".equals(user.getStatus()))
                      .filter(user -> LoginUser.ROLE_CUSTOMER.equals(user.getRole()))
                      .isPresent();
}

/**
 * 加购是 POST，登录后没法重放请求体，所以把商品和数量记进 Session；
 * 登录后的落点也用商品页，用户至少能看到自己刚才在看什么。
 */
private String rememberIntentAndPickTarget(HttpServletRequest request, HttpSession session) {
    if ("POST".equalsIgnoreCase(request.getMethod()) && "/cart".equals(request.getRequestURI())) {
        Long productId = parseLong(request.getParameter("productId"));
        if (productId != null) {
            Integer quantity = parseInt(request.getParameter("quantity"));
            PendingCartAdd.put(session, productId, quantity == null ? 1 : quantity);
            return "/product?id=" + productId;
        }
    }
    
    String query = request.getQueryString();
    return query == null ? request.getRequestURI() : request.getRequestURI() + "?" + query;
}

private Long parseLong(String raw) {
    try {
        return raw == null ? null : Long.valueOf(raw.trim());
    } catch (NumberFormatException ignored) {
        return null;
    }
}

private Integer parseInt(String raw) {
    try {
        return raw == null ? null : Integer.valueOf(raw.trim());
    } catch (NumberFormatException ignored) {
        return null;
    }
}

}
