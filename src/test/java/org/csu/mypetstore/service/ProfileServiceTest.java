package org.csu.mypetstore.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.csu.mypetstore.entity.User;
import org.csu.mypetstore.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P1 个人资料与修改密码的服务端校验规则（PRD 6.7）。
 */
@SpringBootTest
@Transactional
class ProfileServiceTest {

    private static final Long ALICE = 1L;
    private static final String CURRENT_PASSWORD = "PetStore123!";

    @Autowired
    private UserService userService;
    @Autowired
    private UserMapper userMapper;
    @Autowired
    private PasswordEncoder passwordEncoder;

    @Test
    void updatesOnlyAllowedFields() {
        assertThat(userService.updateProfile(ALICE, "  林同学  ", "lin@example.com", "13800001111")).isNull();

        User user = userMapper.selectById(ALICE);
        assertThat(user.getDisplayName()).isEqualTo("林同学");
        assertThat(user.getEmail()).isEqualTo("lin@example.com");
        assertThat(user.getPhone()).isEqualTo("13800001111");
        // 用户名、角色、状态没有入口可改
        assertThat(user.getUsername()).isEqualTo("alice");
        assertThat(user.getRole()).isEqualTo("CUSTOMER");
        assertThat(user.getStatus()).isEqualTo("ENABLED");
    }

    @Test
    void rejectsBadProfileValues() {
        assertThat(userService.updateProfile(ALICE, "  ", null, null)).contains("显示名");
        assertThat(userService.updateProfile(ALICE, "名".repeat(51), null, null)).contains("显示名");
        assertThat(userService.updateProfile(ALICE, "林同学", "a".repeat(101), null)).contains("邮箱");
        assertThat(userService.updateProfile(ALICE, "林同学", null, "1".repeat(31))).contains("电话");
    }

    @Test
    void rejectsWrongOldPassword() {
        assertThat(userService.changePassword(ALICE, "wrong", "NewPass123!", "NewPass123!"))
                .isEqualTo("当前密码不正确");
    }

    @Test
    void rejectsWeakOrMismatchedNewPassword() {
        assertThat(userService.changePassword(ALICE, CURRENT_PASSWORD, "short1!", "short1!"))
                .contains("长度");
        assertThat(userService.changePassword(ALICE, CURRENT_PASSWORD, "abcdefgh", "abcdefgh"))
                .contains("两类");
        assertThat(userService.changePassword(ALICE, CURRENT_PASSWORD, "newpass 123!", "newpass 123!"))
                .contains("空白");
        assertThat(userService.changePassword(ALICE, CURRENT_PASSWORD, "NewPass123!", "OtherPass123!"))
                .contains("不一致");
        assertThat(userService.changePassword(ALICE, CURRENT_PASSWORD, CURRENT_PASSWORD, CURRENT_PASSWORD))
                .contains("不能与当前密码相同");
    }

    @Test
    void changesPasswordAndStoresHash() {
        assertThat(userService.changePassword(ALICE, CURRENT_PASSWORD, "Fresh#Pass123", "Fresh#Pass123"))
                .isNull();

        User user = userMapper.selectById(ALICE);
        assertThat(passwordEncoder.matches("Fresh#Pass123", user.getPasswordHash())).isTrue();
        assertThat(passwordEncoder.matches(CURRENT_PASSWORD, user.getPasswordHash())).isFalse();
    }
}
