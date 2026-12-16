// Run against the selected installed launcher, not the source tree or a Gradle test classpath.
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Map;

class LicenseCatalogProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("catalog and evidence paths required");
        Class<?> catalog = Class.forName("com.ghatana.media.launcher.MediaDevVerifiedLicenseCatalog");
        Map<String, String> environment = Map.of(
                "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE", args[0],
                "MEDIA_LICENSE_SOURCE_CATALOG_FILE", args[0]);
        for (boolean product : new boolean[] { false, true }) {
            Method load = catalog.getDeclaredMethod(product ? "loadProduct" : "load", Map.class);
            load.setAccessible(true);
            Object loaded = load.invoke(null, environment);
            Method ready = catalog.getDeclaredMethod("ready");
            ready.setAccessible(true);
            if (!Boolean.TRUE.equals(ready.invoke(loaded))) throw new IllegalStateException("empty catalog");
            Method verify = catalog.getDeclaredMethod(
                    product ? "verifyProductEvidence" : "verifyEvidence", Path.class);
            verify.setAccessible(true);
            verify.invoke(loaded, Path.of(args[1]));
        }
    }
}
