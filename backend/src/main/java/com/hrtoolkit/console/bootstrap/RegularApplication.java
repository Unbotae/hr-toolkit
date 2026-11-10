package com.hrtoolkit.console.bootstrap;

public final class RegularApplication {
    private RegularApplication() {
    }

    public static void main(String[] args) throws Exception {
        RuntimeOptions options = RuntimeOptions.parseRegular(args, RuntimeBootstrap.applicationDirectory());
        RuntimeBootstrap.run(options);
    }
}
