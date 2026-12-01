package local.glue5;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.provider.OpenableColumns;
import android.os.Looper;
import android.os.PowerManager;
import android.system.ErrnoException;
import android.system.Os;
import android.widget.Toast;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.StringWriter;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** The app's activity: SDL's, with our library (libglue5.so) as the main one. */
public class Glue5Activity extends SDLActivity {
    private static final int REQUEST_TURNIP_ZIP = 47112;
    private static final int REQUEST_GRAPHICS_ARCHIVE = 47113;
    private static final int REQUEST_RESHADE_ARCHIVE = 47114;
    private static final int REQUEST_STUNT_MAPS = 47115;
    private static native String applyOivArchiveNative(String archivePath, String archiveXml,
            String contentRoot, String outputPath, String keysDir);
    private static native String inspectDlcArchiveNative(String archivePath);
    private final Handler turnipHandler = new Handler(Looper.getMainLooper());
    private boolean turnipPickerOpen = false;
    private boolean graphicsPickerOpen = false;
    private boolean reshadePickerOpen = false;
    private boolean stuntMapsPickerOpen = false;
    private volatile boolean vehicleCatalogFetchRunning = false;
    private File stuntMapsTarget = null;
    private PowerManager thermalPowerManager;
    private PowerManager.OnThermalStatusChangedListener thermalStatusListener;

    /** Publish Android's thermal severity for the native adaptive frame pacer. */
    private void publishThermalStatus(int status) {
        try (FileOutputStream out = new FileOutputStream(new File(getFilesDir(), "thermal-status"), false)) {
            out.write(Integer.toString(status).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        } catch (Exception ignored) {
            // Missing telemetry must never affect game startup or rendering.
        }
    }

    private void startThermalMonitoring() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        try {
            thermalPowerManager = (PowerManager) getSystemService(POWER_SERVICE);
            if (thermalPowerManager == null) return;
            publishThermalStatus(thermalPowerManager.getCurrentThermalStatus());
            thermalStatusListener = status -> publishThermalStatus(status);
            thermalPowerManager.addThermalStatusListener(getMainExecutor(), thermalStatusListener);
        } catch (Exception ignored) {
            thermalStatusListener = null;
        }
    }

    @Override
    protected void onDestroy() {
        if (thermalPowerManager != null && thermalStatusListener != null) {
            try { thermalPowerManager.removeThermalStatusListener(thermalStatusListener); }
            catch (Exception ignored) {}
        }
        super.onDestroy();
    }
    private final Runnable turnipImportWatcher = new Runnable() {
        @Override public void run() { checkTurnipImportRequest(); }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Paths used by the optional AdrenoTools Vulkan loader.
        try {
            Os.setenv("GLUE5_NATIVE_LIB_DIR", getApplicationInfo().nativeLibraryDir, true);
            Os.setenv("GLUE5_APP_FILES_DIR", getFilesDir().getAbsolutePath(), true);
            // The native VFS reads approved loose-file replacements from this
            // separate overlay; the original GTA V data directory stays read-only.
            Os.setenv("GLUE5_GRAPHICS_MOD_DIR",
                    "/storage/emulated/0/GTA5/GraphicsMods/active", true);
            Os.setenv("GLUE5_RESHADE_DIR",
                    "/storage/emulated/0/GTA5/GraphicsMods/ReShade", true);
            // Activate the imported custom driver before SDL starts native code.
            // An explicit GLUE5_VULKAN_DRIVER launch extra below can override this
            // (for example, "system" to recover from a bad driver).
            File turnipDir = new File(getFilesDir(), "turnip");
            File driverNameFile = new File(turnipDir, "driver_name");
            String driverName = null;
            if (driverNameFile.isFile()) {
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.FileReader(driverNameFile))) {
                    driverName = reader.readLine();
                } catch (Exception ignored) {}
            }
            boolean validTurnip = driverName != null && !driverName.isEmpty()
                    && driverName.equals(new File(driverName).getName())
                    && driverName.endsWith(".so")
                    && new File(turnipDir, driverName).isFile();
            Os.setenv("GLUE5_VULKAN_DRIVER", validTurnip ? "turnip" : "system", true);
            // Separate folder for user-supplied, extracted PC game data.
            // Launch-intent GLUE5_* extras below may override this default.
            Os.setenv("GLUE5_PC_DATA_DIR", "/storage/emulated/0/GTAV_PC", false);
        } catch (ErrnoException e) {
            // The system Vulkan driver remains available if path setup fails.
        }
        // The same switches as a desktop run, RUST_LOG and GLUE5_*: string
        // extras of the launch intent, set before SDL starts the native main.
        Bundle extras = getIntent().getExtras();
        if (extras != null) {
            for (String key : extras.keySet()) {
                String value = extras.getString(key);
                if (value != null && (key.equals("RUST_LOG") || key.startsWith("GLUE5_"))) {
                    try { Os.setenv(key, value, true); } catch (ErrnoException e) {}
                }
            }
        }
        super.onCreate(savedInstanceState);
        startThermalMonitoring();
        requestPublicStorageAccess();
        // The native Settings page requests the document picker through a
        // marker in this private files directory. No broad storage permission
        // is required, and the import action is available whenever needed.
        turnipHandler.postDelayed(turnipImportWatcher, 500);
    }


    /** Ask Android for access to the user-owned GTA5 folder in shared storage. */
    private void requestPublicStorageAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()) {
            return;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
            Toast.makeText(this,
                    "Allow Glue 5: Allow access to manage all files. Then return to the game.",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this,
                    "Storage permission not opened. You can enable it in Android Settings > Apps > Glue 5 > All files access.",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Open the exact community stunt-map page requested by the in-game F7 menu. */
    private void openStuntRaceChallengePage() {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.gta5-mods.com/maps/stunt-race-challenge-45-all-vehicles"));
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            startActivity(intent);
            Toast.makeText(this, "Opening Stunt Race Challenge 45 download page", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "Cannot open stunt-map page: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void checkTurnipImportRequest() {
        if (isFinishing() || turnipPickerOpen || graphicsPickerOpen || reshadePickerOpen || stuntMapsPickerOpen) return;
        File vehiclePackageRequest = new File(getFilesDir(), "vehicle-package-download-request");
        File vehiclePackageProcessing = new File(getFilesDir(), "vehicle-package-download-request.processing");
        if (vehiclePackageRequest.isFile() && vehiclePackageRequest.renameTo(vehiclePackageProcessing)) {
            downloadVehiclePackage(vehiclePackageProcessing);
            turnipHandler.postDelayed(turnipImportWatcher, 500);
            return;
        }
        File vehicleCatalogRequest = new File(getFilesDir(), "vehicle-catalog-fetch-request");
        if (vehicleCatalogRequest.isFile() && vehicleCatalogRequest.delete()) {
            fetchVehicleCatalog();
            turnipHandler.postDelayed(turnipImportWatcher, 500);
            return;
        }
        File onlineVehiclePageRequest = new File(getFilesDir(), "open-online-vehicle-page-request");
        if (onlineVehiclePageRequest.isFile()) {
            try {
                String requestedUrl = readTextFile(onlineVehiclePageRequest).trim();
                if (!onlineVehiclePageRequest.delete()) throw new Exception("Cannot clear vehicle page request");
                java.net.URI parsed = java.net.URI.create(requestedUrl);
                if (!"https".equalsIgnoreCase(parsed.getScheme())
                        || !"www.gta5-mods.com".equalsIgnoreCase(parsed.getHost())) {
                    throw new Exception("Only verified GTA5-Mods HTTPS pages are allowed");
                }
                Intent browser = new Intent(Intent.ACTION_VIEW, Uri.parse(requestedUrl));
                browser.addCategory(Intent.CATEGORY_BROWSABLE);
                startActivity(browser);
            } catch (Exception e) {
                Toast.makeText(this, "Cannot open vehicle page: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
            turnipHandler.postDelayed(turnipImportWatcher, 500);
            return;
        }
        File stuntRacePageRequest = new File(getFilesDir(), "open-stunt-race-page-request");
        if (stuntRacePageRequest.isFile() && stuntRacePageRequest.delete()) {
            openStuntRaceChallengePage();
            turnipHandler.postDelayed(turnipImportWatcher, 500);
            return;
        }
        File clearGraphicsRequest = new File(getFilesDir(), "graphics-mod-clear-request");
        if (clearGraphicsRequest.isFile() && clearGraphicsRequest.delete()) {
            try {
                clearGraphicsMods();
                Toast.makeText(this, "Graphics mods removed. Original GTA V files are unchanged.", Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "Cannot remove graphics mods: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
            turnipHandler.postDelayed(turnipImportWatcher, 500);
            return;
        }
        File graphicsRequest = new File(getFilesDir(), "graphics-mod-import-request");
        if (graphicsRequest.isFile() && graphicsRequest.delete()) {
            graphicsPickerOpen = true;
            openGraphicsArchivePicker();
            return;
        }
        File reshadeRequest = new File(getFilesDir(), "reshade-import-request");
        if (reshadeRequest.isFile() && reshadeRequest.delete()) {
            reshadePickerOpen = true;
            openReshadeArchivePicker();
            return;
        }
        File stuntRequest = new File(getFilesDir(), "stunt-race-import-request");
        if (stuntRequest.isFile()) {
            try {
                String requestedPath = readTextFile(stuntRequest).trim();
                if (!stuntRequest.delete()) throw new Exception("Cannot clear stunt-map import request");
                File target = new File(requestedPath).getCanonicalFile();
                File parent = target.getParentFile();
                boolean objectMaps = "maps".equals(target.getName()) && parent != null
                        && "glue-trainer".equals(parent.getName());
                boolean raceRoutes = "routes".equals(target.getName()) && parent != null
                        && "maps".equals(parent.getName()) && parent.getParentFile() != null
                        && "glue-trainer".equals(parent.getParentFile().getName());
                if (!objectMaps && !raceRoutes) {
                    throw new Exception("Unsafe stunt-map/race-route destination");
                }
                if (!target.isDirectory() && !target.mkdirs()) {
                    throw new Exception("Cannot create " + target.getAbsolutePath());
                }
                stuntMapsTarget = target;
                stuntMapsPickerOpen = true;
                openStuntMapsPicker();
            } catch (Exception e) {
                stuntRequest.delete();
                Toast.makeText(this, "Stunt-map import unavailable: " + e.getMessage(), Toast.LENGTH_LONG).show();
                turnipHandler.postDelayed(turnipImportWatcher, 500);
            }
            return;
        }
        File request = new File(getFilesDir(), "turnip-import-request");
        if (request.isFile() && request.delete()) {
            turnipPickerOpen = true;
            openTurnipPicker();
            return;
        }
        turnipHandler.postDelayed(turnipImportWatcher, 500);
    }

    /** Stream one catalog-approved package to private storage and verify exact size + SHA-256. */
    private void downloadVehiclePackage(File requestFile) {
        new Thread(() -> {
            File status = new File(getFilesDir(), "vehicle-package-status.json");
            File staging = null;
            java.net.HttpURLConnection connection = null;
            try {
                org.json.JSONObject request = new org.json.JSONObject(readTextFile(requestFile));
                String id = request.getString("id");
                String format = request.optString("format", "rpf_dlc");
                if (!"rpf_dlc".equals(format) && !"loose_files".equals(format)) {
                    throw new Exception("Unsupported vehicle package format");
                }
                String downloadUrl = request.getString("download_url");
                String expectedHash = request.getString("sha256").toLowerCase(java.util.Locale.ROOT);
                long expectedBytes = request.getLong("size_bytes");
                if (!id.matches("[a-z0-9_-]{1,48}")) throw new Exception("Invalid vehicle package ID");
                if (!downloadUrl.startsWith("https://") || downloadUrl.length() > 2048) {
                    throw new Exception("Package URL must use HTTPS");
                }
                if (!expectedHash.matches("[0-9a-f]{64}")) throw new Exception("Invalid package SHA-256");
                if (expectedBytes < 1 || expectedBytes > 1024L * 1024L * 1024L) {
                    throw new Exception("Package must be between 1 byte and 1 GiB");
                }
                File root = new File(getFilesDir(), "vehicles/downloads");
                if (!root.isDirectory() && !root.mkdirs()) throw new Exception("Cannot create private vehicle download folder");
                File canonicalRoot = root.getCanonicalFile();
                File destination = new File(canonicalRoot, id + ".zip");
                if (!canonicalRoot.equals(destination.getCanonicalFile().getParentFile())) {
                    throw new Exception("Unsafe package destination");
                }
                if (destination.exists()) throw new Exception("Package already downloaded; refusing to overwrite");
                staging = new File(canonicalRoot, "." + id + "." + android.os.Process.myPid() + ".part");
                if (staging.exists()) throw new Exception("A package download is already in progress");
                java.net.URL url = new java.net.URL(downloadUrl);
                if (!"https".equalsIgnoreCase(url.getProtocol()) || url.getHost().isEmpty()
                        || url.getUserInfo() != null) throw new Exception("Package URL must be a valid HTTPS URL");
                int code = -1;
                for (int redirect = 0; redirect <= 5; redirect++) {
                    if (!"https".equalsIgnoreCase(url.getProtocol()) || url.getHost().isEmpty()
                            || url.getUserInfo() != null) throw new Exception("Package redirect left HTTPS");
                    connection = (java.net.HttpURLConnection) url.openConnection();
                    connection.setConnectTimeout(15000);
                    connection.setReadTimeout(30000);
                    connection.setInstanceFollowRedirects(false);
                    connection.setRequestMethod("GET");
                    connection.setRequestProperty("Accept", "application/zip, application/octet-stream");
                    code = connection.getResponseCode();
                    if (code == 200) break;
                    if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) {
                        throw new Exception("Package server returned HTTP " + code);
                    }
                    String location = connection.getHeaderField("Location");
                    connection.disconnect();
                    connection = null;
                    if (location == null || redirect == 5) throw new Exception("Too many or invalid package redirects");
                    url = new java.net.URL(url, location);
                }
                if (code != 200 || connection == null) throw new Exception("Package redirect limit exceeded");
                long contentLength = connection.getContentLengthLong();
                if (contentLength >= 0 && contentLength != expectedBytes) {
                    throw new Exception("Server package size does not match catalog");
                }
                java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
                long received = 0;
                try (InputStream input = connection.getInputStream();
                     java.io.BufferedOutputStream output = new java.io.BufferedOutputStream(new FileOutputStream(staging, false))) {
                    byte[] buffer = new byte[64 * 1024];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        received += count;
                        if (received > expectedBytes || received > 1024L * 1024L * 1024L) {
                            throw new Exception("Package exceeded catalog size; download rejected");
                        }
                        digest.update(buffer, 0, count);
                        output.write(buffer, 0, count);
                        if (received % (1024L * 1024L) < count) {
                            writeVehiclePackageStatus(status, "downloading",
                                    "Downloaded " + received + " / " + expectedBytes + " bytes");
                        }
                    }
                    output.flush();
                }
                if (received != expectedBytes) throw new Exception("Incomplete package: received " + received + " of " + expectedBytes + " bytes");
                StringBuilder actual = new StringBuilder(64);
                for (byte b : digest.digest()) actual.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
                if (!expectedHash.equals(actual.toString())) throw new Exception("SHA-256 mismatch; package rejected");
                try (java.io.RandomAccessFile sync = new java.io.RandomAccessFile(staging, "rw")) {
                    sync.getFD().sync();
                }
                if (destination.exists()) throw new Exception("Package appeared during download; refusing to overwrite");
                if (!staging.renameTo(destination)) throw new Exception("Cannot commit verified package");
                staging = null;
                if ("rpf_dlc".equals(format)) {
                    File installedDlc = installVehicleDlcPackage(destination, id);
                    writeVehiclePackageStatus(status, "complete",
                            "GTA V RPF7 preflight passed; DLC staged at " + installedDlc.getAbsolutePath()
                                    + ". Restart Glue 5 to let the native DLC manager scan it.");
                } else {
                    writeVehiclePackageStatus(status, "complete",
                            "Verified ZIP saved: " + destination.getAbsolutePath()
                                    + ". Loose-file vehicle registration is not available yet; no game data was changed.");
                }
            } catch (Exception e) {
                if (staging != null) staging.delete();
                writeVehiclePackageStatus(status, "error",
                        e.getMessage() == null ? "Vehicle package download failed" : e.getMessage());
            } finally {
                if (connection != null) connection.disconnect();
                requestFile.delete();
            }
        }, "Glue5VehiclePackageDownload").start();
    }


    /**
     * Install only the actual DLC directory from a verified community ZIP.
     * The game reads PC data through GLUE5_PC_DATA_DIR on the next launch;
     * its native CExtraContentManager then scans update:/x64/dlcpacks/.
     * Original game data and update.rpf are never modified.
     */
    private File installVehicleDlcPackage(File archive, String catalogId) throws Exception {
        String configuredRoot = Os.getenv("GLUE5_PC_DATA_DIR");
        if (configuredRoot == null || configuredRoot.trim().isEmpty()) {
            throw new Exception("GLUE5_PC_DATA_DIR is not configured");
        }
        File pcRoot = new File(configuredRoot).getCanonicalFile();
        if (!pcRoot.isDirectory() && !pcRoot.mkdirs()) {
            throw new Exception("Cannot create PC data folder: " + pcRoot.getAbsolutePath());
        }
        File packsRoot = new File(pcRoot, "update/x64/dlcpacks");
        if (!packsRoot.isDirectory() && !packsRoot.mkdirs()) {
            throw new Exception("Cannot create GTA V DLC folder: " + packsRoot.getAbsolutePath());
        }
        packsRoot = packsRoot.getCanonicalFile();
        if (!packsRoot.toPath().startsWith(pcRoot.toPath())) {
            throw new Exception("DLC destination escaped the configured PC data folder");
        }

        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive)) {
            String candidateRoot = null;
            String folderName = null;
            boolean candidateFound = false;
            java.util.Enumeration<? extends ZipEntry> scan = zip.entries();
            int scanned = 0;
            while (scan.hasMoreElements()) {
                ZipEntry entry = scan.nextElement();
                if (++scanned > 50000) throw new Exception("Vehicle ZIP has too many entries");
                if (entry.isDirectory()) continue;
                String normalized = normalizeVehicleZipPath(entry.getName());
                if (!normalized.equalsIgnoreCase("dlc.rpf")
                        && !normalized.toLowerCase(java.util.Locale.ROOT).endsWith("/dlc.rpf")) continue;
                int slash = normalized.lastIndexOf('/');
                String root = slash < 0 ? "" : normalized.substring(0, slash);
                String name = root.isEmpty() ? catalogId : root.substring(root.lastIndexOf('/') + 1);
                if (!name.matches("[A-Za-z0-9_-]{1,48}")) {
                    throw new Exception("DLC folder name is not safe: " + name);
                }
                if (candidateFound && !candidateRoot.equalsIgnoreCase(root)) {
                    throw new Exception("Vehicle ZIP contains multiple DLC roots; refusing an ambiguous install");
                }
                candidateFound = true;
                candidateRoot = root;
                folderName = name;
            }
            if (!candidateFound) {
                throw new Exception("No dlc.rpf found in this ZIP; native RPF/DLC install requires a DLC archive");
            }

            File destination = new File(packsRoot, folderName).getCanonicalFile();
            if (!destination.getParentFile().equals(packsRoot)) {
                throw new Exception("Unsafe DLC folder destination");
            }
            if (destination.exists()) {
                throw new Exception("DLC pack already exists: " + folderName + "; existing files were left unchanged");
            }
            File staging = new File(packsRoot,
                    "." + folderName + ".glue5-" + android.os.Process.myPid() + ".staging");
            if (staging.exists() || !staging.mkdirs()) {
                throw new Exception("Cannot create isolated DLC staging folder");
            }
            boolean committed = false;
            try {
                File stagingRoot = staging.getCanonicalFile();
                java.util.HashSet<String> seen = new java.util.HashSet<>();
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                byte[] buffer = new byte[64 * 1024];
                long totalBytes = 0;
                int fileCount = 0;
                boolean archiveFound = false;
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String normalized = normalizeVehicleZipPath(entry.getName());
                    if (entry.isDirectory()) continue;
                    String relative;
                    if (candidateRoot.isEmpty()) {
                        relative = normalized;
                    } else {
                        String prefix = candidateRoot + "/";
                        if (!normalized.regionMatches(true, 0, prefix, 0, prefix.length())) continue;
                        relative = normalized.substring(prefix.length());
                    }
                    if (relative.isEmpty()) continue;
                    if (relative.equalsIgnoreCase("dlc.rpf")) relative = "dlc.rpf";
                    if (++fileCount > 50000) throw new Exception("DLC package has too many files");
                    String key = relative.toLowerCase(java.util.Locale.ROOT);
                    if (!seen.add(key)) throw new Exception("DLC ZIP contains duplicate paths: " + relative);

                    File outputFile = new File(stagingRoot, relative).getCanonicalFile();
                    if (!outputFile.toPath().startsWith(stagingRoot.toPath())) {
                        throw new Exception("DLC ZIP path escaped its staging folder");
                    }
                    File parent = outputFile.getParentFile();
                    if (!parent.isDirectory() && !parent.mkdirs()) {
                        throw new Exception("Cannot create DLC subfolder: " + parent.getAbsolutePath());
                    }

                    long entryBytes = 0;
                    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                    try (InputStream input = zip.getInputStream(entry);
                         FileOutputStream output = new FileOutputStream(outputFile, false)) {
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            entryBytes += count;
                            totalBytes += count;
                            if (entryBytes > 512L * 1024L * 1024L
                                    || totalBytes > 1024L * 1024L * 1024L) {
                                throw new Exception("DLC extraction exceeded the 512 MiB/file or 1 GiB/package safety limit");
                            }
                            crc.update(buffer, 0, count);
                            output.write(buffer, 0, count);
                        }
                        output.flush();
                        output.getFD().sync();
                    }
                    if (entry.getSize() >= 0 && entryBytes != entry.getSize()) {
                        throw new Exception("DLC ZIP entry size mismatch: " + relative);
                    }
                    if (entry.getCrc() >= 0 && crc.getValue() != entry.getCrc()) {
                        throw new Exception("DLC ZIP CRC mismatch: " + relative);
                    }
                    if (relative.equalsIgnoreCase("dlc.rpf")) archiveFound = true;
                }
                File mainRpf = new File(stagingRoot, "dlc.rpf");
                if (!archiveFound || !mainRpf.isFile() || mainRpf.length() == 0) {
                    throw new Exception("DLC archive was not extracted to the package root");
                }
                String rpfValidation = inspectDlcArchiveNative(mainRpf.getAbsolutePath());
                if (rpfValidation == null || !rpfValidation.startsWith("OK:")) {
                    throw new Exception(rpfValidation == null ? "DLC RPF preflight did not return a result"
                            : rpfValidation.startsWith("ERROR:") ? rpfValidation.substring(6) : rpfValidation);
                }
                if (destination.exists() || !staging.renameTo(destination)) {
                    throw new Exception("Cannot atomically publish DLC folder; existing content was not overwritten");
                }
                committed = true;
                return destination;
            } finally {
                if (!committed) deleteVehicleInstallTree(staging);
            }
        }
    }

    /** Normalize and reject unsafe ZIP paths before creating any output file. */
    private static String normalizeVehicleZipPath(String raw) throws Exception {
        if (raw == null || raw.isEmpty()) throw new Exception("Vehicle ZIP contains an empty path");
        String path = raw.replace('\\', '/');
        if (path.startsWith("/") || path.matches("^[A-Za-z]:.*") || path.indexOf('\0') >= 0) {
            throw new Exception("Vehicle ZIP contains an absolute or invalid path");
        }
        String[] parts = path.split("/", -1);
        StringBuilder normalized = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() && i == parts.length - 1 && path.endsWith("/")) continue;
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.indexOf(':') >= 0) {
                throw new Exception("Vehicle ZIP contains an unsafe path component");
            }
            for (int j = 0; j < part.length(); j++) {
                if (Character.isISOControl(part.charAt(j))) {
                    throw new Exception("Vehicle ZIP contains a control character in a path");
                }
            }
            if (normalized.length() > 0) normalized.append('/');
            normalized.append(part);
        }
        if (normalized.length() == 0) throw new Exception("Vehicle ZIP contains an empty normalized path");
        return normalized.toString();
    }

    private static void deleteVehicleInstallTree(File path) {
        if (path == null || !path.exists()) return;
        if (path.isDirectory()) {
            File[] children = path.listFiles();
            if (children != null) {
                for (File child : children) deleteVehicleInstallTree(child);
            }
        }
        path.delete();
    }

    private static void writeVehiclePackageStatus(File file, String state, String message) {
        try (FileOutputStream output = new FileOutputStream(file, false)) {
            org.json.JSONObject status = new org.json.JSONObject();
            status.put("state", state);
            status.put("message", message);
            output.write(status.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            output.getFD().sync();
        } catch (Exception ignored) {}
    }

    /** Fetch the curated public catalog off the UI thread; never accept cleartext HTTP. */
    private void fetchVehicleCatalog() {
        if (vehicleCatalogFetchRunning) return;
        vehicleCatalogFetchRunning = true;
        new Thread(() -> {
            File result = new File(getFilesDir(), "vehicle-catalog.json");
            File status = new File(getFilesDir(), "vehicle-catalog-status.json");
            File temporary = new File(getFilesDir(), "vehicle-catalog.json.part");
            java.net.HttpURLConnection connection = null;
            try {
                java.net.URL url = new java.net.URL(
                        "https://raw.githubusercontent.com/Ravi9733/glue5-android/ai-performance-engine-foundation/catalog/vehicles.json");
                if (!"https".equalsIgnoreCase(url.getProtocol())) throw new Exception("Catalog URL must use HTTPS");
                connection = (java.net.HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(15000);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestMethod("GET");
                connection.setRequestProperty("Accept", "application/json");
                int code = connection.getResponseCode();
                if (code != 200) throw new Exception("Catalog server returned HTTP " + code);
                if (connection.getContentLengthLong() > 2L * 1024L * 1024L) {
                    throw new Exception("Catalog exceeds 2 MiB");
                }
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                try (InputStream input = connection.getInputStream()) {
                    while ((count = input.read(buffer)) != -1) {
                        if (bytes.size() + count > 2 * 1024 * 1024) throw new Exception("Catalog exceeds 2 MiB");
                        bytes.write(buffer, 0, count);
                    }
                }
                org.json.JSONObject parsed = new org.json.JSONObject(
                        new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
                if (parsed.optInt("version", -1) != 1 || !(parsed.opt("vehicles") instanceof org.json.JSONArray)) {
                    throw new Exception("Catalog schema is invalid");
                }
                try (FileOutputStream output = new FileOutputStream(temporary, false)) {
                    output.write(bytes.toByteArray());
                    output.getFD().sync();
                }
                if (result.exists() && !result.delete()) throw new Exception("Cannot replace cached catalog");
                if (!temporary.renameTo(result)) throw new Exception("Cannot commit catalog cache");
                writeVehicleCatalogStatus(status, true, "Catalog updated");
            } catch (Exception e) {
                temporary.delete();
                writeVehicleCatalogStatus(status, false, e.getMessage() == null ? "Catalog fetch failed" : e.getMessage());
            } finally {
                if (connection != null) connection.disconnect();
                vehicleCatalogFetchRunning = false;
            }
        }, "Glue5VehicleCatalog").start();
    }

    private static void writeVehicleCatalogStatus(File file, boolean ok, String message) {
        try (FileOutputStream output = new FileOutputStream(file, false)) {
            org.json.JSONObject status = new org.json.JSONObject();
            status.put("ok", ok);
            status.put("message", message);
            output.write(status.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            output.getFD().sync();
        } catch (Exception ignored) {}
    }

    /** Remove Glue 5's overlay and only package folders created by this importer. */
    private void clearGraphicsMods() throws Exception {
        File root = new File(Environment.getExternalStorageDirectory(), "GTA5/GraphicsMods");
        if (!root.exists()) return;
        File canonicalRoot = root.getCanonicalFile();
        File active = new File(root, "active");
        if (active.exists()) {
            if (!canonicalRoot.equals(active.getCanonicalFile().getParentFile())) {
                throw new Exception("Graphics overlay path is not a safe child of GTA5/GraphicsMods");
            }
            deleteTree(active);
            if (active.exists()) throw new Exception("Cannot remove active graphics overlay");
        }
        File[] children = root.listFiles();
        if (children == null) throw new Exception("Cannot list GTA5/GraphicsMods");
        for (File child : children) {
            if (child.getName().equals("active")) continue;
            boolean importerPackage = child.isDirectory()
                    && (new File(child, "GLUE5_IMPORT_INFO.txt").isFile()
                    || child.getName().endsWith(".installing"));
            if (!importerPackage) continue;
            if (!canonicalRoot.equals(child.getCanonicalFile().getParentFile())) {
                throw new Exception("Unsafe graphics package path: " + child.getName());
            }
            deleteTree(child);
            if (child.exists()) throw new Exception("Cannot remove " + child.getName());
        }
    }

    private void openGraphicsArchivePicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQUEST_GRAPHICS_ARCHIVE);
        } catch (Exception e) {
            graphicsPickerOpen = false;
            Toast.makeText(this, "Cannot open graphics archive picker: " + e.getMessage(), Toast.LENGTH_LONG).show();
            turnipHandler.postDelayed(turnipImportWatcher, 500);
        }
    }

    private void openReshadeArchivePicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQUEST_RESHADE_ARCHIVE);
        } catch (Exception e) {
            reshadePickerOpen = false;
            Toast.makeText(this, "Cannot open ReShade ZIP picker: " + e.getMessage(), Toast.LENGTH_LONG).show();
            turnipHandler.postDelayed(turnipImportWatcher, 500);
        }
    }

    private void openTurnipPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            // Some file providers label ZIPs as application/octet-stream or
            // application/x-zip-compressed. Let the user select the archive;
            // importTurnipZip validates its contents before installing it.
            intent.setType("*/*");
            startActivityForResult(intent, REQUEST_TURNIP_ZIP);
        } catch (Exception e) {
            turnipPickerOpen = false;
            Toast.makeText(this, "Cannot open file picker: " + e.getMessage(), Toast.LENGTH_LONG).show();
            turnipHandler.postDelayed(turnipImportWatcher, 500);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_GRAPHICS_ARCHIVE) {
            graphicsPickerOpen = false;
            try {
                if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                    String installedAt = importGraphicsArchive(data.getData());
                    Toast.makeText(this, installedAt, Toast.LENGTH_LONG).show();
                }
            } catch (Exception e) {
                Toast.makeText(this, "Graphics archive import failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
            } finally {
                turnipHandler.postDelayed(turnipImportWatcher, 500);
            }
            return;
        }
        if (requestCode == REQUEST_RESHADE_ARCHIVE) {
            reshadePickerOpen = false;
            try {
                if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                    String installedAt = importReshadeArchive(data.getData());
                    Toast.makeText(this, installedAt, Toast.LENGTH_LONG).show();
                }
            } catch (Exception e) {
                Toast.makeText(this, "ReShade ZIP import failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
            } finally {
                turnipHandler.postDelayed(turnipImportWatcher, 500);
            }
            return;
        }
        if (requestCode == REQUEST_STUNT_MAPS) {
            stuntMapsPickerOpen = false;
            try {
                if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                    String message = importStuntMaps(data.getData());
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                }
            } catch (Exception e) {
                Toast.makeText(this, "Stunt-map import failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
            } finally {
                stuntMapsTarget = null;
                turnipHandler.postDelayed(turnipImportWatcher, 500);
            }
            return;
        }
        if (requestCode != REQUEST_TURNIP_ZIP) return;
        turnipPickerOpen = false;
        try {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                importTurnipZip(data.getData());
                Toast.makeText(this, "Turnip driver imported. Select Turnip in Settings, then fully restart Glue 5.", Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "Turnip import failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        } finally {
            turnipHandler.postDelayed(turnipImportWatcher, 500);
        }
    }


    private void openStuntMapsPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQUEST_STUNT_MAPS);
        } catch (Exception e) {
            stuntMapsPickerOpen = false;
            stuntMapsTarget = null;
            Toast.makeText(this, "Cannot open stunt-map picker: " + e.getMessage(), Toast.LENGTH_LONG).show();
            turnipHandler.postDelayed(turnipImportWatcher, 500);
        }
    }

    /** Import one XML file or XML files from a ZIP into Glue Trainer's maps folder. */
    private String importStuntMaps(Uri uri) throws Exception {
        if (stuntMapsTarget == null) throw new Exception("Import destination was lost; try again");
        File target = stuntMapsTarget.getCanonicalFile();
        File parent = target.getParentFile();
        boolean objectMaps = "maps".equals(target.getName()) && parent != null
                && "glue-trainer".equals(parent.getName());
        boolean raceRoutes = "routes".equals(target.getName()) && parent != null
                && "maps".equals(parent.getName()) && parent.getParentFile() != null
                && "glue-trainer".equals(parent.getParentFile().getName());
        if (!objectMaps && !raceRoutes) throw new Exception("Unsafe stunt-map/race-route destination");
        if (!target.isDirectory() && !target.mkdirs()) throw new Exception("Cannot create import folder");

        String displayName = "stunt-map.xml";
        try (android.database.Cursor cursor = getContentResolver().query(
                uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.trim().isEmpty()) displayName = name.trim();
            }
        }
        File staging = new File(target, ".stunt-importing");
        deleteTree(staging);
        if (!staging.mkdirs()) throw new Exception("Cannot create temporary import folder");
        int imported = 0;
        long total = 0;
        java.util.HashSet<String> names = new java.util.HashSet<>();
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new Exception("Cannot read selected file");
            String lowerDisplayName = displayName.toLowerCase(java.util.Locale.ROOT);
            if (lowerDisplayName.endsWith(".xml") || (raceRoutes && lowerDisplayName.endsWith(".json"))) {
                String name = safeStuntMapName(displayName, raceRoutes);
                File out = new File(staging, name);
                long limit = name.toLowerCase(java.util.Locale.ROOT).endsWith(".json")
                        ? 8L * 1024L * 1024L : 4L * 1024L * 1024L;
                total = copyStuntXml(input, out, limit);
                imported = 1;
            } else {
                if (!lowerDisplayName.endsWith(".zip")) {
                    throw new Exception(raceRoutes
                            ? "Choose a Rockstar Creator .json file or ZIP containing race JSON files. Extract .rar/.7z first."
                            : "Choose an XML file or ZIP. Extract .rar/.7z archives first, then select the XML inside.");
                }
                try (ZipInputStream zip = new ZipInputStream(input)) {
                    ZipEntry entry;
                    byte[] buffer = new byte[16384];
                    int entries = 0;
                    while ((entry = zip.getNextEntry()) != null) {
                        if (++entries > 512) throw new Exception("ZIP has too many entries (limit 512)");
                        String raw = entry.getName().replace('\\', '/');
                        if (raw.startsWith("/") || raw.matches("^[A-Za-z]:.*")) {
                            throw new Exception("ZIP contains an absolute path");
                        }
                        for (String part : raw.split("/")) {
                            if ("..".equals(part)) throw new Exception("ZIP contains a path traversal entry");
                        }
                        String lowerEntry = raw.toLowerCase(java.util.Locale.ROOT);
                        boolean xmlEntry = lowerEntry.endsWith(".xml");
                        boolean jsonEntry = raceRoutes && lowerEntry.endsWith(".json");
                        if (entry.isDirectory() || (!xmlEntry && !jsonEntry)) {
                            zip.closeEntry();
                            continue;
                        }
                        String base = raw.substring(raw.lastIndexOf('/') + 1);
                        String name = safeStuntMapName(base, raceRoutes);
                        if (!names.add(name.toLowerCase(java.util.Locale.ROOT))) {
                            throw new Exception("ZIP contains duplicate map filenames: " + name);
                        }
                        File out = new File(staging, name);
                        long entryBytes = 0;
                        try (FileOutputStream output = new FileOutputStream(out)) {
                            int count;
                            while ((count = zip.read(buffer)) != -1) {
                                entryBytes += count;
                                total += count;
                                long entryLimit = name.toLowerCase(java.util.Locale.ROOT).endsWith(".json")
                                        ? 8L * 1024L * 1024L : 4L * 1024L * 1024L;
                                if (entryBytes > entryLimit || total > 32L * 1024L * 1024L) {
                                    throw new Exception("Import exceeds 8 MB per JSON / 4 MB per XML or 32 MB total");
                                }
                                output.write(buffer, 0, count);
                            }
                        }
                        imported++;
                        zip.closeEntry();
                    }
                }
            }
            if (imported == 0) throw new Exception(raceRoutes
                    ? "No Rockstar Creator JSON race files were found in the selected ZIP"
                    : "No XML map files were found in the selected ZIP");
            File[] staged = staging.listFiles();
            if (staged == null || staged.length != imported) throw new Exception("Temporary import is incomplete");
            for (File source : staged) {
                String name = source.getName();
                File destination = new File(target, name);
                int suffix = 2;
                while (destination.exists()) {
                    int dot = name.lastIndexOf('.');
                    String stem = dot > 0 ? name.substring(0, dot) : name;
                    String ext = dot > 0 ? name.substring(dot) : "";
                    destination = new File(target, stem + "_" + suffix++ + ext);
                }
                if (!source.renameTo(destination)) throw new Exception("Cannot install map " + name);
            }
        } catch (Exception e) {
            deleteTree(staging);
            throw e;
        }
        deleteTree(staging);
        return imported + (raceRoutes ? " Rockstar race JSON file(s)" : " XML stunt map(s)")
                + " imported to " + target.getAbsolutePath()
                + ". Restart the game to refresh the STUNT RACES list.";
    }

    private String safeStuntMapName(String raw, boolean allowJson) throws Exception {
        String name = new File(raw).getName();
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        String extension = lower.endsWith(".xml") ? ".xml" : (allowJson && lower.endsWith(".json") ? ".json" : "");
        if (extension.isEmpty()) throw new Exception(allowJson
                ? "Race route file must end in .json or .xml"
                : "Object map file must end in .xml");
        String stem = name.substring(0, name.length() - extension.length())
                .replaceAll("[^A-Za-z0-9_-]+", "_")
                .replaceAll("_+", "_");
        if (stem.length() > 64) stem = stem.substring(0, 64);
        if (stem.isEmpty()) throw new Exception("Imported filename has no usable characters");
        return stem + extension;
    }

    private long copyStuntXml(InputStream input, File output, long limit) throws Exception {
        byte[] buffer = new byte[16384];
        long total = 0;
        try (FileOutputStream stream = new FileOutputStream(output)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                total += count;
                if (total > limit) throw new Exception("XML map exceeds 4 MB");
                stream.write(buffer, 0, count);
            }
        }
        return total;
    }

    /**
     * Preserve a ReShade preset ZIP intact in its own folder. No files are
     * written into GTA V's data directory and no Windows DLL is executed.
     */
    private String importReshadeArchive(Uri uri) throws Exception {
        String displayName = "ReShadePreset.zip";
        try (android.database.Cursor cursor = getContentResolver().query(
                uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.trim().isEmpty()) displayName = name.trim();
            }
        }
        // Android document providers often omit the .zip suffix from DISPLAY_NAME
        // even when the selected document is a valid ZIP. Validate the archive
        // signature instead of rejecting it based only on the displayed filename.
        try (InputStream probe = getContentResolver().openInputStream(uri)) {
            if (probe == null) throw new Exception("Cannot read selected ReShade archive");
            byte[] signature = new byte[4];
            int read = 0;
            while (read < signature.length) {
                int count = probe.read(signature, read, signature.length - read);
                if (count < 0) break;
                read += count;
            }
            boolean zipSignature = read == 4 && signature[0] == 'P' && signature[1] == 'K'
                    && ((signature[2] == 3 && signature[3] == 4)
                    || (signature[2] == 5 && signature[3] == 6)
                    || (signature[2] == 7 && signature[3] == 8));
            if (!zipSignature) {
                throw new Exception("Selected file is not a valid ZIP archive (choose the original .zip file)");
            }
        }
        String folderName = displayName.replaceFirst("(?i)\\.(zip|zipx)$", "")
                .replaceAll("[^A-Za-z0-9._ -]", "_").trim();
        if (folderName.isEmpty() || folderName.equals(".") || folderName.equals("..")) folderName = "ReShadePreset";

        File root = new File(Environment.getExternalStorageDirectory(), "GTA5/GraphicsMods/ReShade");
        if (!root.isDirectory() && !root.mkdirs()) {
            throw new Exception("Cannot create GTA5/GraphicsMods/ReShade; enable Glue 5 all-files access");
        }
        File destination = new File(root, folderName);
        int duplicateIndex = 2;
        while (destination.exists()) destination = new File(root, folderName + "_" + duplicateIndex++);
        folderName = destination.getName();
        File staging = new File(root, "." + folderName + ".installing");
        deleteTree(staging);
        if (!staging.mkdirs()) throw new Exception("Cannot create temporary ReShade folder");

        int entries = 0;
        long totalExtracted = 0;
        boolean sawIni = false;
        boolean sawFx = false;
        boolean sawDependencyFile = false;
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new Exception("Cannot read selected ReShade archive");
            try (ZipInputStream zip = new ZipInputStream(input)) {
                ZipEntry entry;
                byte[] buffer = new byte[32768];
                java.util.HashSet<String> extractedFiles = new java.util.HashSet<>();
                while ((entry = zip.getNextEntry()) != null) {
                    if (++entries > 10000) throw new Exception("ReShade archive contains too many files");
                    String raw = entry.getName().replace('\\', '/');
                    if (raw.isEmpty() || raw.startsWith("/") || raw.matches("^[A-Za-z]:.*")) {
                        throw new Exception("ReShade archive contains an unsafe absolute path");
                    }
                    for (String part : raw.split("/")) if (part.equals("..")) {
                        throw new Exception("ReShade archive contains a path traversal entry");
                    }
                    File target = new File(staging, raw);
                    String canonicalRoot = staging.getCanonicalPath() + File.separator;
                    if (!target.getCanonicalPath().startsWith(canonicalRoot)) {
                        throw new Exception("ReShade archive contains an unsafe output path");
                    }
                    if (entry.isDirectory()) {
                        if (!target.isDirectory() && !target.mkdirs()) throw new Exception("Cannot create ReShade subfolder");
                        continue;
                    }
                    if (!extractedFiles.add(raw.toLowerCase(java.util.Locale.ROOT))) {
                        throw new Exception("ReShade archive contains duplicate paths: " + raw);
                    }
                    File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new Exception("Cannot create ReShade subfolder");
                    long entrySize = 0;
                    try (FileOutputStream output = new FileOutputStream(target)) {
                        int count;
                        while ((count = zip.read(buffer)) != -1) {
                            entrySize += count;
                            totalExtracted += count;
                            if (entrySize > 512L * 1024L * 1024L || totalExtracted > 1536L * 1024L * 1024L) {
                                throw new Exception("ReShade archive exceeds the 1.5 GB extraction limit");
                            }
                            output.write(buffer, 0, count);
                        }
                    }
                    String lower = raw.toLowerCase(java.util.Locale.ROOT);
                    if (lower.endsWith(".ini")) sawIni = true;
                    if (lower.endsWith(".fx")) sawFx = true;
                    // ReShade presets commonly split shaders, includes and
                    // texture assets across separate dependency archives.
                    if (lower.endsWith(".fx") || lower.endsWith(".fxh")
                            || lower.endsWith(".h") || lower.endsWith(".dds")
                            || lower.endsWith(".png") || lower.endsWith(".jpg")
                            || lower.endsWith(".jpeg") || lower.endsWith(".bmp")
                            || lower.endsWith(".tga")) {
                        sawDependencyFile = true;
                    }
                }
            }
        } catch (Exception e) {
            deleteTree(staging);
            throw e;
        }
        File activePreset = new File(root, "active-preset.txt");
        if (!sawIni && sawDependencyFile) {
            // Extra effect packs (for example RTGI) are imported into the
            // active preset's folder so its relative include/texture paths
            // remain intact. Existing files are never overwritten.
            try {
                String activePath = readTextFile(activePreset).trim();
                File activeIni = new File(activePath).getCanonicalFile();
                File canonicalRoot = root.getCanonicalFile();
                if (!activeIni.isFile() || !activeIni.getPath().startsWith(canonicalRoot.getPath() + File.separator)) {
                    throw new Exception("Import a ReShade preset ZIP before adding shader dependencies");
                }
                File presetDirectory = activeIni.getParentFile();
                ensureNoMergeCollisions(staging, presetDirectory);
                mergeReShadeFiles(staging, presetDirectory);
                deleteTree(staging);
                installBundledSweetFx(presetDirectory);
                return "ReShade shader dependencies added to " + presetDirectory.getAbsolutePath()
                        + " (existing files preserved; bundled SweetFX effects added)";
            } catch (Exception e) {
                deleteTree(staging);
                throw e;
            }
        }
        if (!sawIni) {
            deleteTree(staging);
            throw new Exception("ZIP must contain a ReShade .ini preset or shader/include/texture dependencies for an active preset");
        }
        if (!staging.renameTo(destination)) {
            deleteTree(staging);
            throw new Exception("Cannot finish installing ReShade preset folder");
        }
        File presetIni = findPresetIni(destination);
        if (presetIni == null) {
            deleteTree(destination);
            throw new Exception("No ReShade preset INI with TechniqueSorting or [TECHNIQUES] was found");
        }
        boolean bundledSweetFx = false;
        try {
            installBundledSweetFx(presetIni.getParentFile());
            bundledSweetFx = true;
        } catch (Exception ignored) {
            // Keep the user's preset import intact even if an APK asset is absent.
        }
        try (FileOutputStream output = new FileOutputStream(activePreset, false)) {
            output.write(presetIni.getCanonicalPath().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return "ReShade preset files installed: " + destination.getAbsolutePath()
                + " (original files preserved; selected " + presetIni.getName()
                + (sawFx ? "; included FX files retained"
                    : bundledSweetFx ? "; bundled SweetFX effects installed"
                    : "; FX dependencies still need to be imported") + ")";
    }

    /** Add the bundled MIT SweetFX package without replacing user-provided files. */
    private void installBundledSweetFx(File presetDirectory) throws Exception {
        File shaderDirectory = new File(presetDirectory, "Shaders");
        copyBundledAssetTree("reshade-shaders/Shaders/ReShade.fxh",
                new File(shaderDirectory, "ReShade.fxh"));
        copyBundledAssetTree("reshade-shaders/Shaders/ReShadeUI.fxh",
                new File(shaderDirectory, "ReShadeUI.fxh"));
        copyBundledAssetTree("reshade-shaders/Shaders/SweetFX",
                new File(shaderDirectory, "SweetFX"));
        copyBundledAssetTree("reshade-shaders/Textures/SweetFX",
                new File(presetDirectory, "Textures/SweetFX"));
    }

    private void copyBundledAssetTree(String assetPath, File destination) throws Exception {
        String[] children = getAssets().list(assetPath);
        if (children != null && children.length > 0) {
            if (!destination.isDirectory() && !destination.mkdirs()) {
                throw new Exception("Cannot create bundled ReShade folder: " + destination);
            }
            for (String child : children) {
                copyBundledAssetTree(assetPath + "/" + child, new File(destination, child));
            }
            return;
        }
        if (destination.isFile()) return; // Never overwrite a user's shader or texture.
        File parent = destination.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new Exception("Cannot create bundled ReShade folder: " + parent);
        }
        try (InputStream input = getAssets().open(assetPath);
             FileOutputStream output = new FileOutputStream(destination, false)) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
    }

    private static String readTextFile(File file) throws Exception {
        try (InputStream input = new FileInputStream(file);
             java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toString(java.nio.charset.StandardCharsets.UTF_8.name());
        }
    }

    private static void ensureNoMergeCollisions(File source, File target) throws Exception {
        File[] children = source.listFiles();
        if (children == null) throw new Exception("Cannot inspect imported shader files");
        for (File child : children) {
            File existing = new File(target, child.getName());
            if (!existing.exists()) continue;
            if (child.isDirectory() && existing.isDirectory()) {
                ensureNoMergeCollisions(child, existing);
            } else {
                throw new Exception("Shader dependency would overwrite an existing file: " + existing.getName());
            }
        }
    }

    private static void mergeReShadeFiles(File source, File target) throws Exception {
        if (!target.isDirectory() && !target.mkdirs()) throw new Exception("Cannot create ReShade dependency folder");
        File[] children = source.listFiles();
        if (children == null) throw new Exception("Cannot read imported shader files");
        for (File child : children) {
            File output = new File(target, child.getName());
            if (child.isDirectory()) {
                mergeReShadeFiles(child, output);
            } else {
                try (InputStream input = new FileInputStream(child);
                     FileOutputStream stream = new FileOutputStream(output, false)) {
                    byte[] buffer = new byte[32768];
                    int count;
                    while ((count = input.read(buffer)) != -1) stream.write(buffer, 0, count);
                }
            }
        }
    }

    private static File findPresetIni(File directory) {
        java.util.ArrayList<File> candidates = new java.util.ArrayList<>();
        collectIniFiles(directory, candidates);
        File fallback = null;
        for (File candidate : candidates) {
            String name = candidate.getName().toLowerCase(java.util.Locale.ROOT);
            if (name.equals("reshade.ini") || name.equals("dxgi.ini") || name.equals("d3d11.ini")) continue;
            if (fallback == null) fallback = candidate;
            try (InputStream input = new FileInputStream(candidate)) {
                byte[] header = new byte[256 * 1024];
                int count = input.read(header);
                if (count <= 0) continue;
                String text = new String(header, 0, count, java.nio.charset.StandardCharsets.UTF_8)
                        .toUpperCase(java.util.Locale.ROOT);
                if (text.contains("[TECHNIQUES]") || text.contains("TECHNIQUESORTING=")) {
                    return candidate;
                }
            } catch (Exception ignored) {}
        }
        return fallback;
    }

    private static void collectIniFiles(File directory, java.util.List<File> output) {
        File[] children = directory.listFiles();
        if (children == null) return;
        java.util.Arrays.sort(children, (left, right) -> left.getName().compareToIgnoreCase(right.getName()));
        for (File child : children) {
            if (child.isDirectory()) collectIniFiles(child, output);
            else if (child.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".ini")) output.add(child);
        }
    }

    /**
     * Safely unpack an OpenIV OIV (ZIP container) or graphics ZIP into a
     * separate user-owned staging directory. It never writes into game/data.
     * OpenIV install.xml instructions are retained as package content; they
     * are not executed as arbitrary file operations.
     */
    private String importGraphicsArchive(Uri uri) throws Exception {
        String displayName = "GraphicsMod";
        try (android.database.Cursor cursor = getContentResolver().query(
                uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.trim().isEmpty()) displayName = name.trim();
            }
        }
        String lowerName = displayName.toLowerCase(java.util.Locale.ROOT);
        if (!lowerName.endsWith(".zip") && !lowerName.endsWith(".oiv")) {
            throw new Exception("Select a .zip or .oiv archive");
        }
        String folderName = displayName.replaceFirst("(?i)\\.(zip|oiv)$", "")
                .replaceAll("[^A-Za-z0-9._ -]", "_").trim();
        if (folderName.isEmpty() || folderName.equals(".") || folderName.equals("..")) folderName = "GraphicsMod";

        File root = new File(Environment.getExternalStorageDirectory(), "GTA5/GraphicsMods");
        if (!root.isDirectory() && !root.mkdirs()) {
            throw new Exception("Cannot create GTA5/GraphicsMods; enable Glue 5 all-files access");
        }
        // Allow importing the same ZIP again without deleting or overwriting
        // the user's previous package. Give repeated imports a stable suffix.
        File destination = new File(root, folderName);
        int duplicateIndex = 2;
        while (destination.exists()) {
            destination = new File(root, folderName + "_" + duplicateIndex++);
        }
        folderName = destination.getName();
        File staging = new File(root, "." + folderName + ".installing");
        deleteTree(staging);
        if (!staging.mkdirs()) throw new Exception("Cannot create temporary graphics package folder");

        int entries = 0;
        long totalExtracted = 0;
        boolean sawContent = false;
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new Exception("Cannot read selected archive");
            try (ZipInputStream zip = new ZipInputStream(input)) {
                ZipEntry entry;
                byte[] buffer = new byte[32768];
                java.util.HashSet<String> extractedFiles = new java.util.HashSet<>();
                while ((entry = zip.getNextEntry()) != null) {
                    if (++entries > 10000) throw new Exception("Archive contains too many files");
                    String raw = entry.getName().replace('\\', '/');
                    if (raw.isEmpty() || raw.startsWith("/") || raw.matches("^[A-Za-z]:.*")) {
                        throw new Exception("Archive contains an unsafe absolute path");
                    }
                    for (String part : raw.split("/")) if (part.equals("..")) {
                        throw new Exception("Archive contains a path traversal entry");
                    }
                    File target = new File(staging, raw);
                    String canonicalRoot = staging.getCanonicalPath() + File.separator;
                    if (!target.getCanonicalPath().startsWith(canonicalRoot)) {
                        throw new Exception("Archive contains an unsafe output path");
                    }
                    if (entry.isDirectory()) {
                        if (target.exists() && !target.isDirectory()) {
                            throw new Exception("Archive path is both a file and a folder: " + raw);
                        }
                        if (!target.isDirectory() && !target.mkdirs()) throw new Exception("Cannot create package folder");
                        continue;
                    }
                    // The runtime resolves mod paths case-insensitively. Reject
                    // ZIP entries that differ only by case so extraction order
                    // cannot decide which replacement becomes active.
                    String outputKey = raw.toLowerCase(java.util.Locale.ROOT);
                    if (!extractedFiles.add(outputKey)) {
                        throw new Exception("Archive contains a duplicate file path: " + raw);
                    }
                    if (target.exists()) {
                        throw new Exception("Archive file collides with an existing folder or entry: " + raw);
                    }
                    File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new Exception("Cannot create package subfolder");
                    long entrySize = 0;
                    try (FileOutputStream output = new FileOutputStream(target)) {
                        int count;
                        while ((count = zip.read(buffer)) != -1) {
                            entrySize += count;
                            totalExtracted += count;
                            if (entrySize > 512L * 1024L * 1024L || totalExtracted > 1536L * 1024L * 1024L) {
                                throw new Exception("Graphics archive exceeds the 1.5 GB extraction limit");
                            }
                            output.write(buffer, 0, count);
                        }
                    }
                    sawContent = true;
                }
            }
        } catch (Exception e) {
            deleteTree(staging);
            throw e;
        }
        if (!sawContent) {
            deleteTree(staging);
            throw new Exception("Archive is empty or is not a supported ZIP-based OIV package");
        }

        File overlay = new File(root, "active");
        if (!overlay.isDirectory() && !overlay.mkdirs()) throw new Exception("Cannot create graphics overlay folder");
        int installed = 0;
        int installedRpf = 0;
        int skippedArchive = 0;
        int skippedUnsupported = 0;
        java.util.ArrayList<String> archiveTargets = new java.util.ArrayList<>();
        java.util.ArrayList<String> archiveWarnings = new java.util.ArrayList<>();
        java.util.ArrayList<File> installedOutputs = new java.util.ArrayList<>();
        try {
            // OpenIV 2.2 uses assembly.xml and stores add-source files under
            // content/. Keep the older install.xml layout as a compatibility path.
            File assemblyXml = findNamedFile(staging, "assembly.xml");
            File installXml = assemblyXml == null ? findNamedFile(staging, "install.xml") : assemblyXml;
            if (installXml != null) {
                boolean standardOiv = assemblyXml != null;
                DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                factory.setXIncludeAware(false);
                factory.setExpandEntityReferences(false);
                try { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", ""); } catch (Exception ignored) {}
                try { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", ""); } catch (Exception ignored) {}
                org.w3c.dom.Document document;
                try (InputStream xml = new java.io.FileInputStream(installXml)) {
                    document = factory.newDocumentBuilder().parse(xml);
                }
                if (standardOiv) {
                    Element packageRoot = document.getDocumentElement();
                    if (packageRoot == null || !"package".equalsIgnoreCase(packageRoot.getTagName())
                            || !"Five".equalsIgnoreCase(packageRoot.getAttribute("target"))) {
                        throw new Exception("Unsupported OIV package: expected a GTA V (Five) assembly.xml");
                    }
                }
                // OIV archives are sometimes wrapped in folders. Resolve content
                // relative to the directory that actually contains assembly.xml.
                File packageRoot = installXml.getParentFile();
                File sourceRoot = standardOiv ? new File(packageRoot, "content") : packageRoot;
                if (standardOiv && !sourceRoot.isDirectory()) {
                    throw new Exception("OIV package is missing its content/ folder beside assembly.xml");
                }
                NodeList archives = document.getElementsByTagName("archive");
                File gameDataRoot = new File(Environment.getExternalStorageDirectory(),
                        "GTA5/game/data");
                int rebuiltArchiveIndex = 0;
                for (int i = 0; i < archives.getLength(); i++) {
                    Node archiveNode = archives.item(i);
                    if (!(archiveNode instanceof Element)) continue;
                    Element archiveElement = (Element) archiveNode;
                    String archivePath = archiveElement.getAttribute("path").trim();
                    if (!archivePath.isEmpty() && archiveTargets.size() < 50) {
                        archiveTargets.add(archivePath);
                    }
                    if (!standardOiv) {
                        // The legacy install.xml importer has no archive-command
                        // executor. Count this explicitly instead of reporting a
                        // successful package with silently ignored RPF edits.
                        skippedArchive++;
                        if (archiveWarnings.size() < 20) {
                            archiveWarnings.add(archivePath + ": legacy install.xml archive operations are unsupported");
                        }
                        continue;
                    }
                    boolean nestedArchive = false;
                    for (Node parent = archiveNode.getParentNode(); parent != null; parent = parent.getParentNode()) {
                        if (parent instanceof Element && "archive".equalsIgnoreCase(((Element) parent).getTagName())) {
                            nestedArchive = true;
                            break;
                        }
                    }
                    if (nestedArchive) continue;
                    String relativeArchive = normalizeWholeRpfPath(archivePath);
                    File originalArchive = relativeArchive == null ? null : safePackageFile(gameDataRoot, relativeArchive);
                    if (originalArchive == null || !originalArchive.isFile()
                            || originalArchive.length() > 512L * 1024L * 1024L) {
                        skippedArchive++;
                        continue;
                    }
                    File rebuiltArchive = new File(staging, "oiv-rpf-" + (rebuiltArchiveIndex++) + ".rpf");
                    try {
                        StringWriter xmlWriter = new StringWriter();
                        TransformerFactory.newInstance().newTransformer().transform(
                                new DOMSource(archiveNode), new StreamResult(xmlWriter));
                        String result = applyOivArchiveNative(
                                originalArchive.getAbsolutePath(), xmlWriter.toString(),
                                sourceRoot.getAbsolutePath(), rebuiltArchive.getAbsolutePath(),
                                new File(getFilesDir(), "rpf-keys").getAbsolutePath());
                        if (result == null || !result.startsWith("OK:")
                                || !rebuiltArchive.isFile()
                                || rebuiltArchive.length() != originalArchive.length()) {
                            skippedArchive++;
                            if (archiveWarnings.size() < 20) {
                                archiveWarnings.add(archivePath + ": " + (result == null ? "native RPF editor returned no result" : result));
                            }
                            if (rebuiltArchive.exists()) rebuiltArchive.delete();
                            continue;
                        }
                        installGraphicsReplacement(rebuiltArchive, overlay, relativeArchive, installedOutputs);
                        installed++;
                        installedRpf++;
                    } catch (Exception archiveError) {
                        skippedArchive++;
                        if (archiveWarnings.size() < 20) {
                            archiveWarnings.add(archivePath + ": " + archiveError.getMessage());
                        }
                        if (rebuiltArchive.exists()) rebuiltArchive.delete();
                    }
                }
                NodeList adds = document.getElementsByTagName("add");
                for (int i = 0; i < adds.getLength(); i++) {
                    Node node = adds.item(i);
                    if (!(node instanceof Element)) continue;
                    Element add = (Element) node;
                    boolean insideArchive = false;
                    for (Node parent = add.getParentNode(); parent != null; parent = parent.getParentNode()) {
                        if (parent instanceof Element && "archive".equalsIgnoreCase(((Element) parent).getTagName())) {
                            insideArchive = true;
                            break;
                        }
                    }
                    if (insideArchive) continue;
                    String source = add.getAttribute("source");
                    String targetPath = standardOiv ? add.getTextContent().trim() : add.getAttribute("destination");
                    if (source.isEmpty() || targetPath.isEmpty()) { skippedUnsupported++; continue; }
                    File sourceFile = safePackageFile(sourceRoot, source);
                    if (sourceFile == null || !sourceFile.isFile()) { skippedUnsupported++; continue; }
                    String relative = normalizeGameDataPath(targetPath);
                    boolean wholeRpf = false;
                    if (relative == null) {
                        relative = normalizeWholeRpfPath(targetPath);
                        wholeRpf = relative != null;
                    }
                    if (relative == null) {
                        skippedUnsupported++;
                        continue;
                    }
                    File original = safePackageFile(gameDataRoot, relative);
                    if (original == null || !original.isFile()
                            || original.length() != sourceFile.length()) {
                        skippedUnsupported++;
                        continue;
                    }
                    // Direct whole-file RPF replacements are mounted as-is. Nested
                    // archive commands are rebuilt in the native RPF path above.
                    installGraphicsReplacement(sourceFile, overlay, relative, installedOutputs);
                    installed++;
                    if (wholeRpf) installedRpf++;
                }
            } else {
                // Many graphics ZIPs contain a wrapper folder (ModName/common/...).
                File looseRoot = findLooseGameRoot(staging);
                int[] zipRpfCount = new int[1];
                installed = importLooseZipFiles(looseRoot, overlay, installedOutputs, zipRpfCount);
                installedRpf += zipRpfCount[0];
            }
        } catch (Exception e) {
            for (int i = installedOutputs.size() - 1; i >= 0; i--) {
                File output = installedOutputs.get(i);
                if (output.exists() && !output.delete()) {
                    e.addSuppressed(new Exception("Could not roll back " + output.getName()));
                }
            }
            deleteTree(staging);
            throw e;
        }

        try {
            File info = new File(staging, "GLUE5_IMPORT_INFO.txt");
            String note = "Graphics package import report\n"
                    + "Archive: " + displayName + "\n"
                    + "Loose-file and edited/whole-file RPF replacements installed: " + installed + "\n"
                    + "RPF archives edited or replaced: " + installedRpf + "\n"
                    + "Nested RPF archive operations not applied or unsupported: " + skippedArchive + "\n"
                    + (archiveWarnings.isEmpty() ? "" : "RPF warnings: " + android.text.TextUtils.join(" | ", archiveWarnings) + "\n")
                    + "RPF archive targets declared by package: " + archiveTargets.size() + "\n"
                    + (archiveTargets.isEmpty() ? "" : "Archive targets: " + android.text.TextUtils.join(", ", archiveTargets) + "\n")
                    + "RPF editor: GTA V RPF7 Open/None/AES; nested Add/Delete and YSC resource replacement supported; 512 MiB per archive. NG/TFIT encryption unsupported.\n"
                    + "Optional AES key file: " + new File(getFilesDir(), "rpf-keys/gtav_aes_key.dat").getAbsolutePath() + "\n"
                    + "Unsupported, missing, or size-mismatched entries: " + skippedUnsupported + "\n"
                    + (installed == 0
                        ? "STATUS: Package extracted, but no game files were activated. This archive may contain only RPF edits or unsupported entries.\n"
                        : "STATUS: Supported loose files and rebuilt RPF archives are active through Glue 5's VFS overlay.\n")
                    + "Original GTA V game/data files were not modified.\n";
            try (FileOutputStream output = new FileOutputStream(info)) {
                output.write(note.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            if (!staging.renameTo(destination)) throw new Exception("Could not finalize graphics package folder");
        } catch (Exception e) {
            for (int i = installedOutputs.size() - 1; i >= 0; i--) {
                File output = installedOutputs.get(i);
                if (output.exists() && !output.delete()) {
                    e.addSuppressed(new Exception("Could not roll back " + output.getName()));
                }
            }
            deleteTree(staging);
            throw e;
        }
        return "Graphics package saved: " + folderName + ". Active replacements: " + installed
                + "; RPF archives edited/replaced: " + installedRpf
                + "; nested RPF operations not applied or unsupported: " + skippedArchive
                + "; other unsupported entries: " + skippedUnsupported
                + (installed == 0 ? ". No game changes were activated; see GLUE5_IMPORT_INFO.txt."
                                  : ". Original game data remains unchanged.");
    }

    /** Find package metadata iteratively so deeply nested ZIP paths cannot exhaust the Java stack. */
    private static File findNamedFile(File root, String name) {
        java.util.ArrayDeque<File> pending = new java.util.ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            File dir = pending.removeFirst();
            File[] children = dir.listFiles();
            if (children == null) continue;
            for (File child : children) {
                if (child.isFile() && child.getName().equalsIgnoreCase(name)) return child;
                if (child.isDirectory() && !java.nio.file.Files.isSymbolicLink(child.toPath())) {
                    pending.addLast(child);
                }
            }
        }
        return null;
    }

    /**
     * Resolve an OIV source path inside the extracted package. OpenIV packages
     * commonly vary path casing between assembly.xml and ZIP entries, while
     * Android's shared storage is case-sensitive. Resolve each component
     * case-insensitively, but reject ambiguous names and every symlink.
     */
    private static File safePackageFile(File root, String path) throws Exception {
        String normalized = path.replace('\\', '/');
        if (normalized.isEmpty() || normalized.startsWith("/")
                || normalized.matches("^[A-Za-z]:.*")) return null;
        String[] parts = normalized.split("/", -1);
        File current = root.getCanonicalFile();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return null;
            if (java.nio.file.Files.isSymbolicLink(current.toPath())) return null;
            File[] children = current.listFiles();
            if (children == null) return null;
            File match = null;
            for (File child : children) {
                if (child.getName().equalsIgnoreCase(part)) {
                    if (match != null) return null; // ambiguous case-folded name
                    match = child;
                }
            }
            if (match == null || java.nio.file.Files.isSymbolicLink(match.toPath())) return null;
            current = match.getCanonicalFile();
            if (!isChildOf(root, current)) return null;
        }
        return current.isFile() ? current : null;
    }

    private static String normalizeGameDataPath(String path) {
        String value = path.replace('\\', '/').replaceAll("^/+", "");
        if (value.matches("^[A-Za-z]:.*")) return null;
        while (value.startsWith("./")) value = value.substring(2);
        if (value.regionMatches(true, 0, "data/", 0, 5)) value = value.substring(5);
        if (value.isEmpty()) return null;
        for (String part : value.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return null;
        }
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains(".rpf/") || lower.endsWith(".rpf") || lower.startsWith("update/")) return null;
        if (!(lower.startsWith("common/") || lower.startsWith("x64/"))) return null;
        return value;
    }

    /** Accept only a complete RPF file path, never a path inside an archive. */
    private static String normalizeWholeRpfPath(String path) {
        String value = path.replace('\\', '/').replaceAll("^/+", "");
        if (value.matches("^[A-Za-z]:.*")) return null;
        while (value.startsWith("./")) value = value.substring(2);
        if (value.regionMatches(true, 0, "data/", 0, 5)) value = value.substring(5);
        if (value.isEmpty()) return null;
        for (String part : value.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return null;
        }
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        if (!lower.endsWith(".rpf") || lower.contains(".rpf/")) return null;
        for (String part : value.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return null;
        }
        if (!(lower.startsWith("common/") || lower.startsWith("x64/") || lower.startsWith("update/"))) return null;
        return value;
    }

    private static boolean isChildOf(File root, File candidate) throws Exception {
        String base = root.getCanonicalPath() + File.separator;
        return candidate.getCanonicalPath().startsWith(base);
    }

    private static void copyFile(File source, File destination) throws Exception {
        try (InputStream input = new java.io.FileInputStream(source);
             FileOutputStream output = new FileOutputStream(destination)) {
            byte[] buffer = new byte[32768];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
    }

    /** Install a replacement without silently overwriting another mod's file. */
    private static void installGraphicsReplacement(File source, File overlay, String relative,
            java.util.ArrayList<File> installedOutputs) throws Exception {
        File output = new File(overlay, relative);
        if (!isChildOf(overlay, output)) throw new Exception("Unsafe graphics overlay path");
        if (output.exists()) {
            throw new Exception("Graphics mod conflict at " + relative
                    + ". Remove all graphics mods before installing a different package set.");
        }
        File parent = output.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new Exception("Cannot create overlay folder for " + relative);
        }
        try {
            copyFile(source, output);
            installedOutputs.add(output);
        } catch (Exception e) {
            output.delete();
            throw e;
        }
    }

    /**
     * Locate common/, x64/ or update/ beneath a ZIP's optional wrapper
     * directory. Only select a directory directly containing a recognized
     * GTA V data root; arbitrary leading folders are never mapped into game paths.
     */
    private static File findLooseGameRoot(File packageRoot) throws Exception {
        java.util.ArrayDeque<File> pending = new java.util.ArrayDeque<>();
        pending.add(packageRoot);
        while (!pending.isEmpty()) {
            File dir = pending.removeFirst();
            File[] children = dir.listFiles();
            if (children == null) continue;
            for (File child : children) {
                if (child.isDirectory() && (child.getName().equalsIgnoreCase("common")
                        || child.getName().equalsIgnoreCase("x64")
                        || child.getName().equalsIgnoreCase("update"))) {
                    return dir;
                }
            }
            for (File child : children) {
                if (child.isDirectory() && !java.nio.file.Files.isSymbolicLink(child.toPath())) {
                    pending.addLast(child);
                }
            }
        }
        return packageRoot;
    }

    private static int importLooseZipFiles(File packageRoot, File overlay,
            java.util.ArrayList<File> installedOutputs, int[] installedRpf) throws Exception {
        int installed = 0;
        java.util.ArrayDeque<File> pending = new java.util.ArrayDeque<>();
        pending.add(packageRoot);
        while (!pending.isEmpty()) {
            File dir = pending.removeFirst();
            File[] children = dir.listFiles();
            if (children == null) continue;
            for (File child : children) {
                if (child.isDirectory()) { pending.add(child); continue; }
                String relative = packageRoot.toURI().relativize(child.toURI()).getPath();
                String targetPath = normalizeGameDataPath(relative);
                boolean wholeRpf = false;
                if (targetPath == null) {
                    targetPath = normalizeWholeRpfPath(relative);
                    wholeRpf = targetPath != null;
                }
                if (targetPath == null) continue;
                File gameDataRoot = new File(Environment.getExternalStorageDirectory(), "GTA5/game/data");
                File original = safePackageFile(gameDataRoot, targetPath);
                if (original == null || !original.isFile()
                        || original.length() != child.length()) continue;
                installGraphicsReplacement(child, overlay, targetPath, installedOutputs);
                installed++;
                if (wholeRpf) installedRpf[0]++;
            }
        }
        return installed;
    }
    private void importTurnipZip(Uri uri) throws Exception {
        File staging = new File(getFilesDir(), "turnip-import");
        deleteTree(staging);
        if (!staging.mkdirs()) throw new Exception("Cannot create temporary driver folder");

        InputStream input = getContentResolver().openInputStream(uri);
        if (input == null) throw new Exception("Cannot read selected ZIP");
        String libraryName = null;
        boolean foundLibrary = false;
        long totalExtracted = 0;
        try (ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            byte[] buffer = new byte[32768];
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String entryName = entry.getName().replace('\\', '/');
                // A multi-ABI archive may contain the same library name for
                // arm32/x86 and arm64. Never let a later non-arm64 entry
                // overwrite the library intended for this arm64-only APK.
                if (entryName.contains("armeabi-v7a/") || entryName.contains("x86/") ||
                        entryName.contains("x86_64/") || entryName.contains("riscv64/")) continue;
                String basename = entryName.substring(entryName.lastIndexOf('/') + 1);
                // Flatten ZIP paths to safe basenames; never use archive paths
                // as output paths.
                if (basename.isEmpty()) continue;

                if ("meta.json".equals(basename)) {
                    byte[] bytes = readZipEntry(zip, 256 * 1024);
                    try {
                        org.json.JSONObject meta = new org.json.JSONObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                        String declared = meta.optString("libraryName", "");
                        if (!declared.isEmpty() && declared.equals(new File(declared).getName())
                                && declared.endsWith(".so")) {
                            libraryName = declared;
                        }
                    } catch (org.json.JSONException ignored) {
                        // A legacy ZIP without valid metadata can still use the
                        // standard libvulkan_freedreno.so filename below.
                    }
                    continue;
                }

                if (!basename.endsWith(".so")) continue;
                File target = new File(staging, basename);
                long fileSize = 0;
                try (FileOutputStream output = new FileOutputStream(target)) {
                    int count;
                    while ((count = zip.read(buffer)) != -1) {
                        fileSize += count;
                        totalExtracted += count;
                        if (fileSize > 96L * 1024L * 1024L || totalExtracted > 256L * 1024L * 1024L) {
                            throw new Exception("Driver ZIP is too large");
                        }
                        output.write(buffer, 0, count);
                    }
                }
                foundLibrary = true;
            }
        }

        if (!foundLibrary) {
            deleteTree(staging);
            throw new Exception("ZIP has no root-level Vulkan driver .so");
        }
        if (libraryName == null) {
            if (new File(staging, "libvulkan_freedreno.so").isFile()) {
                libraryName = "libvulkan_freedreno.so";
            } else {
                File[] candidates = staging.listFiles((dir, name) ->
                        name.startsWith("vulkan.ad") && name.endsWith(".so"));
                if (candidates != null && candidates.length == 1) {
                    libraryName = candidates[0].getName();
                } else {
                    File[] all = staging.listFiles((dir, name) -> name.endsWith(".so"));
                    if (all != null && all.length == 1) libraryName = all[0].getName();
                }
            }
        }
        if (libraryName == null || !new File(staging, libraryName).isFile()) {
            deleteTree(staging);
            throw new Exception("Could not identify the Vulkan driver in ZIP metadata");
        }
        File nameFile = new File(staging, "driver_name");
        try (FileOutputStream output = new FileOutputStream(nameFile)) {
            output.write(libraryName.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        File destination = new File(getFilesDir(), "turnip");
        deleteTree(destination);
        if (!staging.renameTo(destination)) {
            deleteTree(staging);
            throw new Exception("Cannot install driver in private storage");
        }
    }

    private static byte[] readZipEntry(ZipInputStream zip, int limit) throws Exception {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int count;
        while ((count = zip.read(buffer)) != -1) {
            total += count;
            if (total > limit) throw new Exception("Driver metadata is too large");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    /**
     * Delete without following symbolic links. ZIP imports and cleanup must
     * never recurse through a link into unrelated user storage.
     */
    private static void deleteTree(File file) {
        if (file == null || !file.exists() && !java.nio.file.Files.isSymbolicLink(file.toPath())) return;
        try {
            java.nio.file.Files.walkFileTree(file.toPath(), new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(java.nio.file.Path path,
                        java.nio.file.attribute.BasicFileAttributes attrs) throws java.io.IOException {
                    java.nio.file.Files.deleteIfExists(path);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult postVisitDirectory(java.nio.file.Path path,
                        java.io.IOException error) throws java.io.IOException {
                    if (error != null) throw error;
                    java.nio.file.Files.deleteIfExists(path);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (java.io.IOException e) {
            e.printStackTrace();
        }
    }

    @Override
    protected String[] getLibraries() {
        return new String[] { "SDL3", "glue5" };
    }
}
