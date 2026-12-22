package com.hfh.api.modules.auth.service;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.session.TokenSign;
import cn.dev33.satoken.stp.SaLoginModel;
import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hfh.api.config.SysConfigKeys;
import com.hfh.api.exception.BusinessException;
import com.hfh.api.modules.auth.dto.RegisterDTO;
import com.hfh.api.modules.system.entity.ConfigEntity;
import com.hfh.api.modules.system.entity.InstitutionsEntity;
import com.hfh.api.modules.system.entity.RoleEntity;
import com.hfh.api.modules.system.entity.UserEntity;
import com.hfh.api.modules.system.entity.UserRoleEntity;
import com.hfh.api.modules.system.mapper.InstitutionsMapper;
import com.hfh.api.modules.system.mapper.RoleMapper;
import com.hfh.api.modules.system.mapper.UserMapper;
import com.hfh.api.modules.system.mapper.UserRoleMapper;
import com.hfh.api.modules.system.service.ConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 认证服务
 */
@Service
@RequiredArgsConstructor
public class AuthService {

    /** refreshToken 有效期：7天（秒） */
    private static final long REFRESH_TOKEN_TIMEOUT = 7 * 24 * 60 * 60;

    /** refreshToken 标记：用于在 Token-Session 中标识这是一个 refreshToken */
    private static final String REFRESH_TOKEN_MARK = "isRefresh";

    /** refreshToken 在 Token-Session 中保存设备标识的 key */
    private static final String REFRESH_TOKEN_DEVICE_KEY = "deviceId";

    private static final BCryptPasswordEncoder PASSWORD_ENCODER = new BCryptPasswordEncoder();

    /** 登录失败次数 Redis key 前缀 */
    private static final String LOGIN_FAIL_COUNT_KEY = SysConfigKeys.REDIS_LOGIN_FAIL_PREFIX;

    /** 账号锁定 Redis key 前缀 */
    private static final String LOGIN_LOCK_KEY = SysConfigKeys.REDIS_LOGIN_LOCK_PREFIX;

    /** 登录失败次数最大值 */
    private static final int MAX_LOGIN_FAIL_COUNT = 5;

    /** 登录失败次数锁定时间（秒） */
    private static final int LOGIN_FAIL_LOCK_TIMEOUT = 1800;

    /** 同一 IP 跨账号登录失败次数最大值 */
    private static final int MAX_IP_LOGIN_FAIL_COUNT = 20;

    /** 指数退避后单次锁定的最长时长（秒） */
    private static final int LOGIN_LOCK_MAX_TIMEOUT = 24 * 60 * 60;

    private final UserMapper userMapper;
    private final RoleMapper roleMapper;
    private final UserRoleMapper userRoleMapper;
    private final InstitutionsMapper institutionsMapper;
    private final ConfigService configService;
    private final CaptchaService captchaService;
    private final StringRedisTemplate redisTemplate;

    /**
     * 用户登录（双 token 模式）
     * 支持使用用户名或邮箱登录
     *
     * @param account  用户名或邮箱
     * @param password 密码
     * @param deviceId 设备标识（Web-UUID）
     * @param loginIp  登录IP地址
     * @return 登录成功返回 accessToken + refreshToken，失败返回错误信息
     */
    public Map<String, Object> login(String account, String password, String deviceId, String loginIp) {
        if (account == null || account.isEmpty()) {
            throw new BusinessException("用户名或密码错误");
        }

        // 失败计数按「账号 + IP」维度隔离，避免攻击者从其他 IP 锁死任意已知账号
        String clientIp = (loginIp == null || loginIp.isEmpty()) ? "unknown" : loginIp;
        String accountPair = account + ":" + clientIp;

        // 检查账号+IP 是否因失败次数过多被锁定
        String lockKey = LOGIN_LOCK_KEY + accountPair;
        if (Boolean.TRUE.equals(redisTemplate.hasKey(lockKey))) {
            long remainSeconds = redisTemplate.getExpire(lockKey);
            throw new BusinessException("登录失败次数过多，账号已锁定，请 " + remainSeconds + " 秒后重试");
        }

        // 检查来源 IP 是否因跨账号撞库被限流
        String ipLockKey = SysConfigKeys.REDIS_LOGIN_IP_LOCK_PREFIX + clientIp;
        if (Boolean.TRUE.equals(redisTemplate.hasKey(ipLockKey))) {
            long remainSeconds = redisTemplate.getExpire(ipLockKey);
            throw new BusinessException("登录失败次数过多，请 " + remainSeconds + " 秒后重试");
        }

        UserEntity user;
        if (account.contains("@")) {
            user = userMapper.selectOne(
                    new QueryWrapper<UserEntity>().eq("email", account)
            );
        } else {
            user = userMapper.selectOne(
                    new QueryWrapper<UserEntity>().eq("username", account)
            );
        }
        if (user == null || !PASSWORD_ENCODER.matches(password, user.getPassword())) {
            int remainingAttempts = handleLoginFail(account, clientIp);
            if (remainingAttempts < 0) {
                throw new BusinessException("登录失败次数过多，请稍后再试");
            }
            if (remainingAttempts > 0) {
                throw new BusinessException("用户名或密码错误，还可重试 " + remainingAttempts + " 次");
            }
            throw new BusinessException("登录失败次数过多，账号已锁定，请稍后再试");
        }

        // 登录成功，清除失败次数
        clearLoginFail(account, clientIp);

        // 校验同一账号同时在线设备数量是否超出限制
        checkMaxOnlineDevices(user.getId(), deviceId);

        // 登录生成双 token，使用 deviceId 区分设备，并记录登录 IP
        return createTokenPair(user.getId(), deviceId, loginIp);
    }

    /**
     * 校验同一账号在线设备数量是否超出限制
     * 如果当前设备不在线且已超出最大设备数，则抛出异常
     *
     * @param userId   用户ID
     * @param deviceId 当前登录设备标识
     */
    private void checkMaxOnlineDevices(Long userId, String deviceId) {
        int maxDevices = configService.getIntConfigValue(SysConfigKeys.LOGIN_MAX_ONLINE_DEVICES, 3);
        if (maxDevices <= 0) {
            return;
        }

        SaSession session = StpUtil.getSessionByLoginId(userId, false);
        if (session == null) {
            return;
        }

        String currentDevice = (deviceId != null && !deviceId.isEmpty()) ? deviceId : "web";
        // 获取当前账号所有 accessToken 对应的 tokenSign（排除 refreshToken）
        long onlineAccessCount = session.getTokenSignList().stream()
                .filter(sign -> !sign.getDevice().startsWith("refresh-"))
                .count();

        // 当前设备已在线，不需要校验
        boolean currentOnline = session.getTokenSignList().stream()
                .filter(sign -> !sign.getDevice().startsWith("refresh-"))
                .anyMatch(sign -> currentDevice.equals(sign.getDevice()));
        if (currentOnline) {
            return;
        }

        if (onlineAccessCount >= maxDevices) {
            throw new BusinessException("当前账号同时在线设备数量已达上限，请先退出其他设备后再登录");
        }

        // 超出最大设备数时，按 tokenSignList 顺序踢掉最早的设备
        // int needKick = accessTokenSigns.size() - maxDevices + 1;
        // if (needKick > 0) {
        //     for (int i = 0; i < needKick && i < accessTokenSigns.size(); i++) {
        //         TokenSign sign = accessTokenSigns.get(i);
        //         StpUtil.logoutByTokenValue(sign.getValue());
        //         // 同时踢掉该设备对应的 refreshToken
        //         String refreshDevice = "refresh-" + sign.getDevice();
        //         session.getTokenSignList().stream()
        //                 .filter(s -> refreshDevice.equals(s.getDevice()))
        //                 .findFirst()
        //                 .ifPresent(s -> StpUtil.logoutByTokenValue(s.getValue()));
        //     }
        // }
    }

    /**
     * 生成双 token（accessToken + refreshToken）
     * refreshToken 会存入独立的 Token-Session，并按设备标识区分
     *
     * @param userId   用户ID
     * @param deviceId 设备标识
     * @param loginIp  登录IP地址
     * @return 包含 accessToken 和 refreshToken 的 map
     */
    private Map<String, Object> createTokenPair(Long userId, String deviceId, String loginIp) {
        String device = (deviceId != null && !deviceId.isEmpty()) ? deviceId : "web";

        // 生成 accessToken
        StpUtil.login(userId, new SaLoginModel().setDevice(device));
        SaTokenInfo tokenInfo = StpUtil.getTokenInfo();

        // 在 accessToken 的 Token-Session 中记录登录 IP
        SaSession accessTokenSession = StpUtil.getTokenSessionByToken(tokenInfo.getTokenValue());
        if (accessTokenSession != null && loginIp != null && !loginIp.isEmpty()) {
            accessTokenSession.set("loginIp", loginIp);
        }

        // 生成 refreshToken，使用 refresh-{device} 作为设备标识；
        // 显式设置 activeTimeout 与绝对有效期一致，避免活跃用户的 refreshToken 因空闲过期而被强制重新登录
        StpUtil.login(userId, new SaLoginModel()
                .setDevice("refresh-" + device)
                .setTimeout(REFRESH_TOKEN_TIMEOUT)
                .setActiveTimeout(REFRESH_TOKEN_TIMEOUT));
        String refreshTokenValue = StpUtil.getTokenValue();

        // 在 refreshToken 的 Token-Session 中标记，用于刷新时校验
        SaSession refreshTokenSession = StpUtil.getTokenSessionByToken(refreshTokenValue);
        if (refreshTokenSession != null) {
            refreshTokenSession.set(REFRESH_TOKEN_MARK, true);
            refreshTokenSession.set(REFRESH_TOKEN_DEVICE_KEY, device);
        }

        Map<String, Object> data = new HashMap<>();
        data.put("accessToken", tokenInfo.getTokenValue());
        data.put("refreshToken", refreshTokenValue);
        return data;
    }

    /**
     * 处理登录失败：按「账号 + IP」累计失败次数，同时按 IP 维度限流
     *
     * @param account  账号
     * @param clientIp 来源 IP
     * @return 剩余可尝试次数；0 表示账号+IP 已被锁定，-1 表示 IP 已被限流
     */
    private int handleLoginFail(String account, String clientIp) {
        int maxAttempts = getConfigInt(SysConfigKeys.LOGIN_MAX_ATTEMPTS, MAX_LOGIN_FAIL_COUNT);
        int lockDuration = getConfigInt(SysConfigKeys.LOGIN_LOCK_DURATION, LOGIN_FAIL_LOCK_TIMEOUT);
        int ipMaxAttempts = getConfigInt(SysConfigKeys.LOGIN_IP_MAX_ATTEMPTS, MAX_IP_LOGIN_FAIL_COUNT);
        int maxLockDuration = getConfigInt(SysConfigKeys.LOGIN_LOCK_MAX_DURATION, LOGIN_LOCK_MAX_TIMEOUT);

        String accountPair = account + ":" + clientIp;
        String failKey = LOGIN_FAIL_COUNT_KEY + accountPair;
        long failCount = incrementWithExpire(failKey, lockDuration);

        // IP 维度跨账号累计，防止同一来源撞库
        String ipFailKey = SysConfigKeys.REDIS_LOGIN_IP_FAIL_PREFIX + clientIp;
        long ipFailCount = incrementWithExpire(ipFailKey, lockDuration);
        if (ipFailCount >= ipMaxAttempts) {
            redisTemplate.opsForValue().set(SysConfigKeys.REDIS_LOGIN_IP_LOCK_PREFIX + clientIp, "1",
                    Duration.ofSeconds(lockDuration));
            redisTemplate.delete(ipFailKey);
            return -1;
        }

        if (failCount >= maxAttempts) {
            long duration = nextLockDuration(accountPair, lockDuration, maxLockDuration);
            redisTemplate.opsForValue().set(LOGIN_LOCK_KEY + accountPair, "1", Duration.ofSeconds(duration));
            redisTemplate.delete(failKey);
            return 0;
        }

        return maxAttempts - (int) failCount;
    }

    /**
     * 登录成功后清除失败次数，并重置指数退避计数
     */
    private void clearLoginFail(String account, String clientIp) {
        String accountPair = account + ":" + clientIp;
        redisTemplate.delete(LOGIN_FAIL_COUNT_KEY + accountPair);
        redisTemplate.delete(SysConfigKeys.REDIS_LOGIN_LOCK_COUNT_PREFIX + accountPair);
    }

    /**
     * 读取整型配置，配置缺失或非法时回退默认值
     */
    private int getConfigInt(String configKey, int defaultValue) {
        int value = configService.getIntConfigValue(configKey, defaultValue);
        return value > 0 ? value : defaultValue;
    }

    /**
     * 递增计数并设置过期时间（仅首次设置）
     */
    private long incrementWithExpire(String key, int expireSeconds) {
        Long count = redisTemplate.opsForValue().increment(key);
        if (count == null) {
            return 1L;
        }
        if (count == 1L) {
            redisTemplate.expire(key, Duration.ofSeconds(expireSeconds));
        }
        return count;
    }

    /**
     * 计算下一次锁定时长：基础时长按连续锁定次数指数退避，并限制上限
     */
    private long nextLockDuration(String accountPair, int baseSeconds, int maxSeconds) {
        String countKey = SysConfigKeys.REDIS_LOGIN_LOCK_COUNT_PREFIX + accountPair;
        Long lockTimes = redisTemplate.opsForValue().increment(countKey);
        if (lockTimes == null) {
            lockTimes = 1L;
        }
        if (lockTimes == 1L) {
            redisTemplate.expire(countKey, Duration.ofSeconds(maxSeconds));
        }
        long duration = baseSeconds;
        for (long i = 1; i < lockTimes && duration < maxSeconds; i++) {
            duration *= 2;
        }
        return Math.min(duration, maxSeconds);
    }

    /**
     * 退出登录（按设备退出）
     * 仅注销当前设备的 accessToken 和对应 refreshToken，不影响其他设备
     */
    public void logout() {
        if (!StpUtil.isLogin()) {
            return;
        }
        Object loginId = StpUtil.getLoginId();
        String currentToken = StpUtil.getTokenValue();
        String device = StpUtil.getLoginDevice();

        // 注销当前设备对应的 refreshToken
        SaSession session = StpUtil.getSessionByLoginId(loginId, false);
        if (session != null) {
            String refreshDevice = "refresh-" + device;
            for (TokenSign sign : session.getTokenSignList()) {
                if (refreshDevice.equals(sign.getDevice())) {
                    StpUtil.logoutByTokenValue(sign.getValue());
                    break;
                }
            }
        }

        // 注销当前 accessToken
        StpUtil.logoutByTokenValue(currentToken);
    }

    /**
     * 刷新 accessToken
     * 使用 refreshToken 换取新的 accessToken
     *
     * @param refreshToken refreshToken 值
     * @param loginIp    登录IP地址
     * @return 新的 accessToken + refreshToken
     */
    public Map<String, Object> refresh(String refreshToken, String loginIp) {
        // 校验 refreshToken 是否有效
        Object loginId = StpUtil.getLoginIdByToken(refreshToken);
        if (loginId == null) {
            throw new BusinessException("refreshToken 已失效，请重新登录");
        }

        // 校验该 token 是否为 refreshToken（防止 accessToken 被冒用刷新）
        SaSession tokenSession = StpUtil.getTokenSessionByToken(refreshToken);
        if (tokenSession == null || !Boolean.TRUE.equals(tokenSession.get(REFRESH_TOKEN_MARK))) {
            throw new BusinessException("无效的 refreshToken");
        }

        // 读取设备标识，刷新后保持同一设备
        String deviceId = tokenSession.getString(REFRESH_TOKEN_DEVICE_KEY);

        // 作废旧 refreshToken
        StpUtil.logoutByTokenValue(refreshToken);

        // 生成新的双 token
        return createTokenPair(Long.valueOf(loginId.toString()), deviceId, loginIp);
    }

    /**
     * 用户注册
     *
     * @param dto 注册信息
     * @return 注册成功后的用户信息 + 双 token
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> register(RegisterDTO dto) {
        // 1. 校验注册功能是否开启
        ConfigEntity registerEnableConfig = configService.getConfigByKey(SysConfigKeys.REGISTER_ENABLE);
        if (registerEnableConfig == null || !"true".equalsIgnoreCase(registerEnableConfig.getConfigValue())) {
            throw new BusinessException("注册功能已关闭");
        }

        // 2. 校验两次密码是否一致
        if (!Objects.equals(dto.getPassword(), dto.getConfirmPassword())) {
            throw new BusinessException("两次输入的密码不一致");
        }

        // 3. 校验用户名是否已存在
        UserEntity existUser = userMapper.selectOne(
                new QueryWrapper<UserEntity>().eq("username", dto.getUsername())
        );
        if (existUser != null) {
            throw new BusinessException("用户名已存在");
        }

        // 4. 校验邮箱是否已存在
        if (dto.getEmail() != null && !dto.getEmail().isEmpty()) {
            UserEntity existEmailUser = userMapper.selectOne(
                    new QueryWrapper<UserEntity>().eq("email", dto.getEmail())
            );
            if (existEmailUser != null) {
                throw new BusinessException("邮箱已被注册");
            }
        }

        // 5. 校验邮箱验证码
        ConfigEntity verifyCodeConfig = configService.getConfigByKey(SysConfigKeys.REGISTER_VERIFY_CODE_ENABLE);
        if (verifyCodeConfig != null && "true".equalsIgnoreCase(verifyCodeConfig.getConfigValue())) {
            if (dto.getVerifyCode() == null || dto.getVerifyCode().isEmpty()) {
                throw new BusinessException("邮箱验证码不能为空");
            }
            boolean codeValid = captchaService.verifyEmailCode(dto.getEmail(), dto.getVerifyCode());
            if (!codeValid) {
                throw new BusinessException("邮箱验证码错误或已过期");
            }
        }

        // 6. 保存用户信息
        UserEntity user = new UserEntity();
        user.setUsername(dto.getUsername());
        user.setPassword(PASSWORD_ENCODER.encode(dto.getPassword()));
        user.setNickname(dto.getNickname());
        user.setEmail(dto.getEmail());
        user.setPhone(dto.getPhone());
        user.setStatus(1);
        user.setCreatedAt(new Date());
        user.setUpdatedAt(new Date());

        // 7. 分配默认机构
        String defaultInstitutionCode = configService.getConfigValue(SysConfigKeys.REGISTER_DEFAULT_INSTITUTION, "main");
        if (defaultInstitutionCode != null && !defaultInstitutionCode.isEmpty()) {
            InstitutionsEntity defaultInstitution = institutionsMapper.selectOne(
                    new QueryWrapper<InstitutionsEntity>().eq("institution_code", defaultInstitutionCode)
            );
            if (defaultInstitution != null) {
                user.setInstitutionId(defaultInstitution.getId());
            }
        }

        userMapper.insert(user);

        // 8. 分配默认角色
        String defaultRoleCode = configService.getConfigValue(SysConfigKeys.REGISTER_DEFAULT_ROLE, "common_user");
        RoleEntity defaultRole = roleMapper.selectOne(
                new QueryWrapper<RoleEntity>().eq("role_code", defaultRoleCode)
        );
        if (defaultRole != null) {
            UserRoleEntity userRole = new UserRoleEntity();
            userRole.setUserId(user.getId());
            userRole.setRoleId(defaultRole.getId());
            userRole.setCreatedAt(new Date());
            userRole.setUpdatedAt(new Date());
            userRoleMapper.insert(userRole);
        }

        // 9. 注册成功后直接登录并生成双 token
        return createTokenPair(user.getId(), dto.getDeviceId(), null);
    }
}
