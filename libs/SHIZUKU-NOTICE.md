# Shizuku API (bundled)

`shizuku-api-13.1.5.jar` is the merged classes.jar of the official
dev.rikka.shizuku api/provider/aidl/shared 13.1.5 AARs from Maven Central
(https://repo1.maven.org/maven2/dev/rikka/shizuku/), MD5
4cb531513c3215de36369fb80b79edea. Shizuku API is Apache-2.0 licensed
(https://github.com/RikkaApps/Shizuku-API). Bundled so the ADB edition
can actually talk to Shizuku (pingBinder / checkSelfPermission /
requestPermission / newProcess) and receive its binder via
ShizukuProvider; without it every Shizuku probe silently failed.
