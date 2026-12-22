package com.hfh.api.modules.monitor.oss.config;

import com.hfh.api.modules.system.service.ConfigService;
import io.minio.MinioClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.util.StringUtils;

/**
 * 动态 OSS 配置与客户端
 * <p>
 * 配置优先级：环境变量/application-*.yaml 的 oss.* 属性（部署级） &gt; sys_config 系统配置（运行时可在后台修改） &gt; 默认值。
 * 容器部署时由 compose 注入 MinIO 环境变量即可开箱使用；本地未设置环境变量时沿用 sys_config 配置。
 * </p>
 */
@Slf4j
@Configuration
@EnableConfigurationProperties
public class DynamicOssConfig {

    @Autowired
    private ConfigService configService;

    @Bean
    @ConfigurationProperties(prefix = "oss")
    public OssProperties yamlOssProperties() {
        return new OssProperties();
    }

    @Bean
    public OssProperties ossProperties() {
        OssProperties yaml = yamlOssProperties();
        OssProperties properties = new OssProperties();
        properties.setProvider(resolve("oss.provider", yaml.getProvider(), "minio"));
        properties.setEndpoint(resolve("oss.endpoint", yaml.getEndpoint(), null));
        properties.setAccessKey(resolve("oss.accessKey", yaml.getAccessKey(), null));
        properties.setSecretKey(resolve("oss.secretKey", yaml.getSecretKey(), null));
        properties.setBucketName(resolve("oss.bucket_name", yaml.getBucketName(), null));
        properties.setCustomDomain(resolve("oss.custom_domain", yaml.getCustomDomain(), null));
        properties.setRegion(resolve("oss.region", yaml.getRegion(), null));
        properties.setDomain(resolve("oss.domain", yaml.getDomain(), null));
        log.info("OSS 配置加载：provider={}, endpoint={}, bucketName={}",
                properties.getProvider(), properties.getEndpoint(), properties.getBucketName());
        // 可选依赖：配置不完整时仅告警，不阻断启动，实际调用 OSS 时再报错
        if (!StringUtils.hasText(properties.getEndpoint())
                || !StringUtils.hasText(properties.getAccessKey())
                || !StringUtils.hasText(properties.getSecretKey())) {
            log.warn("OSS 配置不完整（endpoint/accessKey/secretKey 为空），OSS 相关功能不可用，请在系统配置中补全");
        }
        return properties;
    }

    // 懒加载：OSS 凭据默认留空，启动阶段不强制创建客户端，实际使用 OSS 时再校验配置
    @Bean
    @Lazy
    public MinioClient minioClient() {
        OssProperties properties = ossProperties();
        String endpoint = properties.getEndpoint();
        String accessKey = properties.getAccessKey();
        String secretKey = properties.getSecretKey();
        if (!StringUtils.hasText(endpoint) || !StringUtils.hasText(accessKey) || !StringUtils.hasText(secretKey)) {
            throw new RuntimeException("MinIO 配置不完整：endpoint/accessKey/secretKey 不能为空");
        }
        log.info("初始化 MinIO 客户端：endpoint={}", endpoint);
        return MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();
    }

    /**
     * 解析单个配置项：环境变量/yaml 非空优先，其次 sys_config，最后使用默认值
     */
    private String resolve(String key, String yamlValue, String defaultValue) {
        if (StringUtils.hasText(yamlValue)) {
            return yamlValue;
        }
        String value = configService.getConfigValue(key);
        return StringUtils.hasText(value) ? value : defaultValue;
    }
}
