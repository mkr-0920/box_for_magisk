/** Android 16 resolver helper. The shell wrapper checks APN and resolver state. */
public final class CtwapDns {
    public static void main(String[] args) {
        try {
            configure(args);
        } catch (Throwable error) {
            error.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void configure(String[] args) throws Exception {
        if (args.length < 3 || args.length > 4 || !args[1].equals("apply")) {
            throw new IllegalArgumentException("Usage: CtwapDns <netId> apply <dns> [<dns>]");
        }
        int netId = Integer.parseInt(args[0]);
        if (netId <= 0) {
            throw new IllegalArgumentException("Invalid network ID");
        }
        // The AIDL classes live in service-connectivity.jar on the target phone.
        Class<?> manager = Class.forName("android.os.ServiceManager");
        Object binder = manager.getMethod("getService", String.class)
                .invoke(null, "dnsresolver");
        if (binder == null) {
            throw new IllegalStateException("dnsresolver service unavailable");
        }
        Object resolver = Class.forName("android.net.IDnsResolver$Stub")
                .getMethod("asInterface", Class.forName("android.os.IBinder"))
                .invoke(null, binder);
        Class<?> parcel = Class.forName("android.net.ResolverParamsParcel");
        Object config = parcel.getConstructor().newInstance();
        // Resolver defaults observed on the target Android 16 phone.
        String[] fields = {"netId", "sampleValiditySeconds", "successThreshold",
                "minSamples", "maxSamples", "baseTimeoutMsec", "retryCount"};
        int[] values = {netId, 1800, 25, 8, 64, 5000, 2};
        for (int i = 0; i < fields.length; i++) {
            parcel.getField(fields[i]).setInt(config, values[i]);
        }
        parcel.getField("servers").set(config, java.util.Arrays.copyOfRange(args, 2, args.length));
        parcel.getField("domains").set(config, new String[0]);
        parcel.getField("tlsName").set(config, "");
        parcel.getField("tlsServers").set(config, new String[0]);
        Class.forName("android.net.IDnsResolver")
                .getMethod("setResolverConfiguration", parcel).invoke(resolver, config);
        System.out.println("DNS configured for netId=" + netId);
    }
}
