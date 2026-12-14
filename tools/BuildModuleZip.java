import java.io.*;
import java.nio.file.*;
import java.util.Enumeration;
import java.util.zip.*;

/**
 * Build a clean KernelSU/Magisk module zip from a dual-format WeKit APK:
 * drops the APK v2/v3 signing block (raw bytes, not zip entries) so root
 * managers parse the archive trivially, and rewrites module.prop versionCode.
 */
public class BuildModuleZip {
    public static void main(String[] args) throws Exception {
        String apkPath = args[0], zipPath = args[1], versionCode = args[2], versionName = args[3];
        byte[] moduleProp = ("id=wekit_zygisk\nname=WeKit\nversion=" + versionName +
            "\nversionCode=" + versionCode + "\nauthor=ujhhgtg\ndescription=WeKit (source build) — Zygisk mode. Manage per-Android-user injection targets from the KernelSU WebUI.\n#updateJson=\n").getBytes("UTF-8");

        try (ZipFile zip = new ZipFile(apkPath);
             ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zipPath))) {
            byte[] buf = new byte[1 << 16];
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                // Skip v1 signature files; the module zip is not installed as a package.
                if (name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".MF") ||
                    name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC"))) continue;
                if (name.equals("module.prop")) {
                    ZipEntry np = new ZipEntry(name);
                    np.setTime(e.getTime());
                    out.putNextEntry(np);
                    out.write(moduleProp);
                    out.closeEntry();
                    continue;
                }
                try (InputStream in = zip.getInputStream(e)) {
                    ZipEntry ne = new ZipEntry(name);
                    ne.setTime(e.getTime());
                    out.putNextEntry(ne);
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.closeEntry();
                }
            }
        }
        System.out.println("wrote " + zipPath + " (" + new File(zipPath).length() + " bytes)");
    }
}
