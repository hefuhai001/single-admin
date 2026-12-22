package com.hfh.api.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 启动必需配置校验器
 * <p>
 * 用途：在容器创建业务 Bean 之前集中校验数据库、Redis 等必需配置，缺失时一次性列出全部缺失项并中止启动，
 * 避免以 placeholder 解析异常等难以定位的形式失败；OSS、邮件等可选外部依赖不在此阻断启动。
 * </p>
 * <p>
 * 使用位置：Spring 容器启动阶段自动执行（BeanFactoryPostProcessor），无需业务代码调用。
 * </p>
 * <p>
 * 输入：Spring Environment（包含 application-*.yaml、.env、环境变量及测试动态属性）。
 * </p>
 * <p>
 * 输出：校验通过时无副作用（可选配置缺失仅输出 WARN 日志）；校验失败抛出 IllegalStateException 并列出缺失配置项。
 * </p>
 */
@Slf4j
@Component
public class RequiredConfigValidator implements BeanFactoryPostProcessor, EnvironmentAware {

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        List<String> profiles = resolveProfiles();
        List<String> missing = new ArrayList<>();

        require(missing, "spring.datasource.url", "数据库连接地址");
        require(missing, "spring.datasource.username", "数据库账号（LOCAL_MYSQL_USER / MYSQL_USER）");
        require(missing, "spring.datasource.password", "数据库密码（LOCAL_MYSQL_PASSWORD / MYSQL_PASSWORD）");
        require(missing, "spring.data.redis.host", "Redis 地址（REDIS_HOST）");

        if (profiles.contains("prod")) {
            // 生产环境强制要求 Redis 密码，避免误连无鉴权实例
            require(missing, "spring.data.redis.password", "Redis 密码（REDIS_PASSWORD）");
        } else if (!hasText(getProperty("spring.data.redis.password"))) {
            log.warn("Redis 未配置密码，仅适用于本地无鉴权实例");
        }

        if (!missing.isEmpty()) {
            throw new IllegalStateException("启动配置校验失败（profile=" + profiles + "），缺少必需配置项："
                    + String.join("；", missing) + "。请检查项目根目录 .env 或对应环境变量");
        }
        log.info("启动必需配置校验通过：profile={}", profiles);
    }

    private List<String> resolveProfiles() {
        String[] active = environment.getActiveProfiles();
        if (active.length > 0) {
            return Arrays.asList(active);
        }
        return Arrays.asList(environment.getDefaultProfiles());
    }

    private void require(List<String> missing, String key, String hint) {
        if (!hasText(getProperty(key))) {
            missing.add(key + "（" + hint + "）");
        }
    }

    private String getProperty(String key) {
        try {
            return environment.getProperty(key);
        } catch (IllegalArgumentException e) {
            // 占位符无法解析时视为缺失，由统一校验输出明确提示
            return null;
        }
    }

    private boolean hasText(String value) {
        return StringUtils.hasText(value);
    }
}
