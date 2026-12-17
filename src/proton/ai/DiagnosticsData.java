package proton.ai;

import proton.core.*;
import proton.core.AppState.CompanionAbort;
import proton.core.AppState.ExecutionMode;
import proton.core.AppState.LockSource;
import proton.core.AppState.Prefs;
import proton.docs.*;
import proton.automation.*;
import proton.automation.GeminiComputerUseEngine.MagneticSnapper;
import proton.automation.GeminiComputerUseEngine.SniperZoom;
import proton.automation.HumanCursor.ScreenCoords;
import proton.automation.RoutineEngine.TriggerMonitor;
import proton.automation.UiaOcrBridge.ScreenMap;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.live.*;

import javax.swing.*;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import javax.sound.sampled.*;
import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
public final class DiagnosticsData {
    public static final int KIND_HEALTH   = 1;
    public static final int KIND_STORAGE  = 2;
    public static final int KIND_BATTERY  = 3;
    public static final int KIND_NETWORK  = 4;
    public static final int KIND_ORGANIZE = 5;

    public final int kind;
    public final String title;
    public final String spokenSummary;
    public final boolean sortByCpu;
    public final SystemKit.HealthSnapshot health;
    public final List<SystemKit.DriveInfo> drives;
    public final SystemKit.BatteryInfo battery;
    public final SystemKit.NetworkInfo network;
    public final FileOrganizer.OrganizeResult organize;

    private DiagnosticsData(int kind, String title, String spokenSummary, boolean sortByCpu,
                            SystemKit.HealthSnapshot health, List<SystemKit.DriveInfo> drives,
                            SystemKit.BatteryInfo battery, SystemKit.NetworkInfo network,
                            FileOrganizer.OrganizeResult organize) {
        this.kind = kind;
        this.title = title;
        this.spokenSummary = spokenSummary;
        this.sortByCpu = sortByCpu;
        this.health = health;
        this.drives = drives;
        this.battery = battery;
        this.network = network;
        this.organize = organize;
    }

    public static DiagnosticsData health(SystemKit.HealthSnapshot h, boolean sortByCpu, String spoken) {
        return new DiagnosticsData(KIND_HEALTH, "S Y S T E M   H E A L T H", spoken, sortByCpu, h,
                h == null ? Collections.emptyList() : h.drives, null, null, null);
    }

    public static DiagnosticsData storage(List<SystemKit.DriveInfo> drives, String spoken) {
        return new DiagnosticsData(KIND_STORAGE, "S T O R A G E", spoken, false, null,
                drives == null ? Collections.emptyList() : drives, null, null, null);
    }

    public static DiagnosticsData battery(SystemKit.BatteryInfo b, String spoken) {
        return new DiagnosticsData(KIND_BATTERY, "B A T T E R Y", spoken, false, null,
                Collections.emptyList(), b, null, null);
    }

    public static DiagnosticsData network(SystemKit.NetworkInfo n, String spoken) {
        return new DiagnosticsData(KIND_NETWORK, "N E T W O R K", spoken, false, null,
                Collections.emptyList(), null, n, null);
    }

    public static DiagnosticsData organize(FileOrganizer.OrganizeResult o) {
        String raw = o.folderName == null ? "FILES" : o.folderName.toUpperCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            if (i > 0) sb.append(' ');
            sb.append(raw.charAt(i));
        }
        return new DiagnosticsData(KIND_ORGANIZE, sb + "   O R G A N I Z E D", o.summaryText, false, null,
                Collections.emptyList(), null, null, o);
    }
}
