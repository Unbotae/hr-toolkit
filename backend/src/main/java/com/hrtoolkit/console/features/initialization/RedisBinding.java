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
        ToolkitConfig.Redis target = current == null || !current.isExplicitTarget() ? null : current.toConfig();
        if (target == null || !matches(binding.getRedis(), target)) {
            throw new IllegalArgumentException("Redis 目标未确认，请在绑定的 application.yml 中明确配置唯一的主机、端口和逻辑库，并重新验证绑定");
        }
        return target;
    }

    private static boolean matches(ToolkitConfig.Redis saved, ToolkitConfig.Redis target) {
        return target.getHost().equalsIgnoreCase(saved.getHost()) && target.getPort() == saved.getPort()
                && target.getDatabase() == saved.getDatabase()
                && target.getPassword().equals(saved.getPassword() == null ? "" : saved.getPassword())
                && (saved.getSourcePath() == null || saved.getSourcePath().equalsIgnoreCase(target.getSourcePath()));
    }

    public static ToolkitConfig.Redis requireRedisFlushTarget(ToolkitConfig.Initialization binding) {
        ToolkitConfig.ModuleState module = binding.getModules().get("REDIS");
        if (!binding.isRedisEnabled() || !binding.isRedisVerified() || binding.isRevalidationPending()
                || (!binding.getModules().isEmpty() && (module == null || !"PASSED".equals(module.getStatus())))) {
            throw new IllegalArgumentException("当前项目的 Redis 未通过验证");
        }
        return requireRedisTarget(binding);
    }

    public static ToolkitConfig.Redis requireRedisFlushTarget(ToolkitConfig.Initialization original,
                                                             ToolkitConfig.Initialization current) {
        ToolkitConfig.Redis target = requireRedisFlushTarget(current);
        if (!original.isRedisEnabled() || !original.isRedisVerified()
                || !current.getApplicationConfigPath().equals(original.getApplicationConfigPath())
                || !matches(original.getRedis(), target)) {
            throw new IllegalArgumentException("Redis 绑定已变化，请重新确认清理目标");
        }
        return target;
    }
}
