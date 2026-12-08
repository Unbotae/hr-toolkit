package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import java.nio.file.Paths;

public final class RedisBinding {
    private static final ApplicationConfigDetector DETECTOR = new ApplicationConfigDetector();

    private RedisBinding() { }

    public static ToolkitConfig.Redis requireRedisTarget(ToolkitConfig.Initialization binding) {
        String path = binding.getApplicationConfigPath();
        ApplicationConfigDetection.RedisCandidate current = path == null ? null
                : DETECTOR.detectRedis(Paths.get(path));
        ToolkitConfig.Redis saved = binding.getRedis();
        if (current == null || !current.isExplicitTarget() || !current.getHost().equalsIgnoreCase(saved.getHost())
                || current.getPort() != saved.getPort() || current.getDatabase() != saved.getDatabase()
                || !current.password().equals(saved.getPassword() == null ? "" : saved.getPassword())
                || (saved.getSourcePath() != null && !saved.getSourcePath().equals(current.getSourcePath()))) {
            throw new IllegalArgumentException("Redis 目标未确认，请在绑定的 application.yml 中明确配置唯一的主机、端口和逻辑库，并重新验证绑定");
        }
        return current.toConfig();
    }

    public static ToolkitConfig.Redis requireRedisFlushTarget(ToolkitConfig.Initialization binding) {
        if (!binding.isRedisEnabled() || !binding.isRedisVerified()) {
            throw new IllegalArgumentException("当前项目的 Redis 未通过验证");
        }
        return requireRedisTarget(binding);
    }
}
