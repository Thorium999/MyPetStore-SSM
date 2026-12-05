package org.csu.mypetstore.controller;

import jakarta.servlet.http.HttpSession;
import org.csu.mypetstore.entity.User;
import org.csu.mypetstore.service.UserService;
import org.csu.mypetstore.session.LoginSession;
import org.csu.mypetstore.session.LoginUser;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * P1：个人资料与修改密码。两项都只作用于当前登录用户，用户 ID 从 Session 取，不接受表单自报。
 */
@Controller
public class ProfileController {

    private final UserService userService;

    public ProfileController(UserService userService) {
        this.userService = userService;
    }

    @GetMapping("/profile")
    public String profile(HttpSession session, Model model) {
        LoginUser login = LoginSession.get(session);
        User user = userService.findById(login.id()).orElseThrow();
        model.addAttribute("user", user);
        return "profile";
    }

    @PostMapping("/profile")
    public String updateProfile(@RequestParam(required = false) String displayName,
                                @RequestParam(required = false) String email,
                                @RequestParam(required = false) String phone,
                                HttpSession session,
                                RedirectAttributes redirect) {
        LoginUser login = LoginSession.get(session);
        String error = userService.updateProfile(login.id(), displayName, email, phone);
        if (error != null) {
            redirect.addFlashAttribute("error", error);
            redirect.addFlashAttribute("displayName", displayName);
            redirect.addFlashAttribute("email", email);
            redirect.addFlashAttribute("phone", phone);
            return "redirect:/profile";
        }

        // 显示名会出现在顶栏，同步更新会话里的最小身份
        LoginSession.set(session, new LoginUser(login.id(), login.username(),
                displayName.trim(), login.role()));
        redirect.addFlashAttribute("notice", "资料已保存");
        return "redirect:/profile";
    }

    @GetMapping("/password")
    public String passwordPage() {
        return "password";
    }

    @PostMapping("/password")
    public String changePassword(@RequestParam(required = false) String oldPassword,
                                 @RequestParam(required = false) String newPassword,
                                 @RequestParam(required = false) String confirmPassword,
                                 HttpSession session,
                                 RedirectAttributes redirect) {
        LoginUser login = LoginSession.get(session);
        String error = userService.changePassword(login.id(), oldPassword, newPassword, confirmPassword);
        if (error != null) {
            redirect.addFlashAttribute("error", error);
            return "redirect:/password";
        }

        // 改密成功后结束本浏览器会话，要求用新密码重新登录
        session.invalidate();
        return "redirect:/signon?changed=1";
    }
}
