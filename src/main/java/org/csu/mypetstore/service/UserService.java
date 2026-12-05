package org.csu.mypetstore.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.csu.mypetstore.entity.User;
import org.csu.mypetstore.mapper.UserMapper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

@Service public class UserService {

private static final int NAME_MAX = 50;
private static final int EMAIL_MAX = 100;
private static final int PHONE_MAX = 30;

private static final int PASSWORD_MIN = 8;
private static final int PASSWORD_MAX = 32;
private static final int PASSWORD_MAX_BYTES = 72;

private final UserMapper userMapper;
private final PasswordEncoder passwordEncoder;

public UserService(UserMapper userMapper, PasswordEncoder passwordEncoder) {
    this.userMapper = userMapper;
    this.passwordEncoder = passwordEncoder;
}

public Optional<User> findByUsername(String username) {
    return Optional.ofNullable(userMapper.selectOne(Wrappers.<User>lambdaQuery()
                                                            .eq(User::getUsername, username)));
}

public Optional<User> findById(Long id) {
    return Optional.ofNullable(userMapper.selectById(id));
}

/**
 * 只允许改显示名、邮箱、电话；用户名、角色、状态根本不在这里出现，接口层面就改不了。
 * 返回 null 表示成功，否则是给用户看的错误文案。
 */
@Transactional
public String updateProfile(Long userId, String displayName, String email, String phone) {
    User user = userMapper.selectById(userId);
    if (user == null)
        return "账号不存在";
    
    String name = trim(displayName);
    String mail = trim(email);
    String tel = trim(phone);
    
    if (name.isEmpty() || name.length() > NAME_MAX)
        return "显示名不能为空，且不超过 " + NAME_MAX + " 个字符";
    if (mail.length() > EMAIL_MAX)
        return "邮箱不能超过 " + EMAIL_MAX + " 个字符";
    if (tel.length() > PHONE_MAX)
        return "电话不能超过 " + PHONE_MAX + " 个字符";
    
    // 必须用显式 set：MyBatis-Plus 的 updateById 默认跳过 null 字段，
    // 那样"把邮箱清空"就成了空操作
    userMapper.update(null, Wrappers.<User>lambdaUpdate()
                                     .set(User::getDisplayName, name)
                                     .set(User::getEmail, mail.isEmpty() ? null : mail)
                                     .set(User::getPhone, tel.isEmpty() ? null : tel)
                                     .eq(User::getId, userId));
    return null;
}

/**
 * 修改密码：校验旧密码、长度、UTF-8 字节数、字符类别，且不得与旧密码相同。
 * 返回 null 表示成功。
 */
@Transactional
public String changePassword(Long userId, String oldPassword, String newPassword, String confirmPassword) {
    User user = userMapper.selectById(userId);
    if (user == null)
        return "账号不存在";
    
    if (oldPassword == null || !passwordEncoder.matches(oldPassword, user.getPasswordHash()))
        return "当前密码不正确";
    
    if (newPassword == null || newPassword.isEmpty())
        return "新密码不能为空";
    if (!newPassword.equals(confirmPassword))
        return "两次输入的新密码不一致";
    if (newPassword.length() < PASSWORD_MIN || newPassword.length() > PASSWORD_MAX)
        return "新密码长度需为 " + PASSWORD_MIN + "—" + PASSWORD_MAX + " 个字符";
    if (newPassword.getBytes(StandardCharsets.UTF_8).length > PASSWORD_MAX_BYTES)
        return "新密码过长（UTF-8 编码不能超过 " + PASSWORD_MAX_BYTES + " 字节）";
    if (newPassword.chars().anyMatch(Character::isWhitespace))
        return "新密码不能包含空白字符";
    if (characterClasses(newPassword) < 2)
        return "新密码需至少包含字母、数字、符号中的两类";
    if (passwordEncoder.matches(newPassword, user.getPasswordHash()))
        return "新密码不能与当前密码相同";
    
    user.setPasswordHash(passwordEncoder.encode(newPassword));
    userMapper.updateById(user);
    return null;
}

/**
 * 统计字母、数字、符号各出现过哪几类。
 */
private int characterClasses(String password) {
    boolean letter = false;
    boolean digit = false;
    boolean symbol = false;
    for (char c : password.toCharArray()) {
        if (Character.isLetter(c))
            letter = true;
        else if (Character.isDigit(c))
            digit = true;
        else if (!Character.isWhitespace(c))
            symbol = true;
    }
    return (letter ? 1 : 0) + (digit ? 1 : 0) + (symbol ? 1 : 0);
}

private String trim(String value) {
    return value == null ? "" : value.trim();
}

}
