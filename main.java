/*
 * PROTON AI
 * Copyright (c) 2026 Dev365. All rights reserved.
 * Repository: https://github.com/Hellototech/Proton
 *
 * Single-file desktop AI workstation -- no backend, no external dependencies.
 * First launch asks for API keys; they are stored locally in ~/.proton-ai.properties.
 * javac main.java && java main
 */

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;

import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.awt.geom.*;
import java.awt.font.FontRenderContext;
import java.awt.font.TextLayout;
import java.awt.image.BufferedImage;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.imageio.ImageIO;
import javax.sound.sampled.*;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

public class main {

    /* ============================================================
     *  VERSIONING & BRAND IDENTITY (Single Source of Truth)
     * ============================================================ */
    static final String APP_NAME            = "PROTON AI";
    static final String APP_VERSION         = "v0.1.1"; // <-- Change version here
    static final String APP_COMPANY         = "Dev365";
    static final String APP_COPYRIGHT_SHORT = "\u00A9 2026 " + APP_COMPANY;
    static final String APP_COPYRIGHT       = APP_COPYRIGHT_SHORT + ". All rights reserved.";

    /* ============================================================
     *  PROVIDER / API KEY CONFIGURATION
     *  Keys are entered on first launch and stored locally in
     *  ~/.proton-ai.properties. Nothing is baked into the source.
     * ============================================================ */
    static volatile String googleKey = "";
    static volatile String openrouterKey = "";

    /** How long the chrome-less splash stays on screen (spec: 8-10 s). */
    static final int SPLASH_MS = 9000;

    public static void main(String[] args) {
        System.out.println("[proton] " + APP_NAME + " " + APP_VERSION + " \u2014 " + APP_COPYRIGHT_SHORT);
        System.setProperty("swing.aatext", "true");
        System.setProperty("awt.useSystemAAFontSettings", "on");

        EventQueue.invokeLater(() -> {
            // 1) Floating 460x440 obsidian liquid-glass splash, centered on screen.
            final LoadingWindow loading = new LoadingWindow(SPLASH_MS);
            loading.setVisible(true);
            loading.toFront();
            loading.start();

            // Run real boot tasks in the background and report stages into the splash telemetry log.
            Thread boot = new Thread(() -> {
                try {
                    loading.pushStage("Decoding brand assets & fonts");
                    BrandLogo.getBase();
                    String fam = Fnt.FAM;
                    if (fam == null) loading.pushStage("Initializing fallback font");

                    Thread.sleep(900);
                    loading.pushStage("Loading local BYOK configuration");
                    loadSavedConfig();
                    UserFacts.name();

                    Thread.sleep(1100);
                    loading.pushStage("Audio DSP & Noise Suppressor ready");
                    int nl = Prefs.getInt("noise", 1);
                    if (nl >= 0 && nl <= 2) NoiseSuppressor.level = nl;

                    Thread.sleep(1200);
                    loading.pushStage("Syncing memory and skills");
                    SkillStore.list();
                    Brain.refreshContextAsync();

                    Thread.sleep(1000);
                    loading.pushStage("System ready");
                } catch (Throwable ignored) {}
            }, "proton-boot");
            boot.setDaemon(true);
            boot.start();

            // 2) After the splash: first-run setup, or straight into the app.
            javax.swing.Timer timer = new javax.swing.Timer(SPLASH_MS, e -> {
                loading.stopAnim();
                loading.dispose();
                loadSavedConfig();
                if (hasSavedConfig()) {
                    launchMain();
                } else {
                    new SetupWindow(false).setVisible(true);
                }
            });
            timer.setRepeats(false);
            timer.start();
        });
    }

    static String cleanKey(String k) {
        if (k == null) return "";
        String t = k.trim();
        return t.startsWith("PASTE") ? "" : t;
    }

    static void loadSavedConfig() {
        googleKey = cleanKey(Prefs.getString("googleKey", ""));
        openrouterKey = cleanKey(Prefs.getString("openrouterKey", ""));
    }

    static boolean hasSavedConfig() {
        return !googleKey.isEmpty() || !openrouterKey.isEmpty();
    }

    static void launchMain() {
        ProtonFrame frame;
        try {
            frame = new ProtonFrame();
        } catch (Throwable t) {
            t.printStackTrace();
            JOptionPane.showMessageDialog(null, "Could not start PROTON:\n" + t,
                    "PROTON", JOptionPane.ERROR_MESSAGE);
            return;
        }
        showWithFade(frame);
        UpdateKit.startAutoWatch();
    }

    static void restartApp() {
        try {
            // 1) Packaged Hermes-style EXE: relaunch the native launcher directly (no console window)
            if ("true".equalsIgnoreCase(System.getProperty("proton.packaged"))) {
                String jpkgExe = System.getProperty("jpackage.app-path", "");
                if (!jpkgExe.isEmpty() && new File(jpkgExe).isFile()) {
                    new ProcessBuilder(jpkgExe).start();
                    System.exit(0);
                    return;
                }
                String appDir = System.getProperty("proton.appdir", "");
                String exeName = System.getProperty("proton.exe", "");
                if (!appDir.isEmpty() && !exeName.isEmpty()) {
                    File exe = new File(new File(appDir).getParentFile(), exeName);
                    if (exe.isFile()) {
                        new ProcessBuilder(exe.getAbsolutePath()).start();
                        System.exit(0);
                        return;
                    }
                }
            }

            // 2) Running from source / dev mode (unchanged)
            String javaBin = System.getProperty("java.home") + File.separator
                    + "bin" + File.separator + "java";
            String cp = System.getProperty("java.class.path");
            File source = new File(System.getProperty("user.dir", "."), "main.java");
            File codeRoot = null;
            try {
                codeRoot = new File(main.class.getProtectionDomain()
                        .getCodeSource().getLocation().toURI());
            } catch (Throwable ignored) {}

            List<String> cmd = new ArrayList<>();
            cmd.add(javaBin);
            if (codeRoot != null && codeRoot.isDirectory() && new File(codeRoot, "main.class").isFile()) {
                cmd.add("-cp");
                cmd.add(codeRoot.getAbsolutePath());
                cmd.add("main");
            } else if (codeRoot != null && codeRoot.isFile()) {
                cmd.add("-jar");
                cmd.add(codeRoot.getAbsolutePath());
            } else if (source.isFile()) {
                cmd.add("-cp");
                cmd.add(cp == null || cp.isEmpty() ? "." : cp);
                cmd.add(source.getAbsolutePath());
            } else {
                cmd.add("-cp");
                cmd.add(cp == null || cp.isEmpty() ? "." : cp);
                cmd.add("main");
            }
            new ProcessBuilder(cmd).start();
        } catch (Throwable ignored) {
            // Keep the current window alive if the relaunch could not be started.
            return;
        }
        System.exit(0);
    }

    /** Soft 320 ms opacity fade-in so the splash hands off cleanly to the UI. */
    private static void showWithFade(JFrame frame) {
        final long t0 = System.nanoTime();
        final javax.swing.Timer fade = new javax.swing.Timer(16, null);
        try {
            frame.setOpacity(0f);
        } catch (Throwable ignored) {
            frame.setVisible(true);
            return;
        }
        fade.addActionListener(e -> {
            float p = Math.min(1f, (System.nanoTime() - t0) / 320_000_000f);
            try { frame.setOpacity(p); } catch (Throwable ignored) {}
            if (p >= 1f) fade.stop();
        });
        frame.setVisible(true);
        fade.start();
    }
}

/* =============================================================== */
/*  BRAND LOGO -- embedded 256x256 32-bit RGBA circular PNG      */
/* =============================================================== */

final class BrandLogo {
    private static final String B64_A = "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";
    private static final String B64_B = "Gl+j8TVa9HziFS/4OYQhiBEwMolripboJMsX+fgFL6x1PXqehZjniee84D6OnkPBpThFcdujZMKVCIWcbzHbGn2R4VcF2tXIaSSyOAhGDnWJdYpBBCNF5Fj+dsahMBECiQ0DvOS3lhb5/4YeRZGI5utEBOIo5gn8jMRJ0FLECdC5NKVjas792vJp5QT0dvxNMjyoosDHamTA6MP42O9X6IMYJ0dsgDmeTuDe3dCmHYL26EnoT52D8RxFYH4R9DcrYH5QC9sXLmZ62vrfSf4tJPQuVnnGXv2EJQBGTj208wT9us5oYFAczF2MAHQBal7BJxSIxXzt8zXQZ5bSdRTCNvYC/AdnI+COEwjqeRShNx5F2I0UgpuzENUzD4m3V6H9xHoM+LAen+e5UOh0YsAzZSzAFUjqXY7AFLZ9W9wJ0/D5/3emIAVguq4HXbGzwTQeUwufprQgrc8h73IDHM56bMp04u333HhqqhtTBlRjLO37kNZnMaT5GdyZdBi3xR5G77gL6BWfh+uTL6Nro1K0b1qF9FYONGvjREpbJ+I71iGmswORnWsR0qUKwZ3KSP48+Lc9A1vrwyT/Plb+P2FrsQG2Zr/DbPwbqz+tXNI3FIBPWP1p8WLeYmMUAWCDZbU0WUlNsdEhD6o8rTq9ZPiPFdkMGM6KP9jK5/79SOA7FPktUosIiACI1fd28onlFwHwlV59eZ1FfMNXHASFRHXsDWPmH8lszwoXcDdBmxzAqhRIW89qrwc/xKrPahlMYoSKO3mGDZ+VOJyNNEK2mUSPeJkgWSNI3MhFBBtu1BskCbNs5Fsk4VskMJcx73ApWML/L+FvZ+OOtqALYq5iyT+WRCxfG8vHcUugxb39L9Bj5HMF/K7YxQStcyxFVS29z8VxWxiz9FiKTBxFJvZVuq5XLRGJfVlBi+XvEOGIfZ7PzyWeYSyjMKjZmDIfg1Xa6wrkysFGJAUycgJ/81iKHvefXEosbBCXFNRwkj1iEMxwi/wiBjJbUEYFjGi6B+9kIV0mCyXy+KZMhtGYQpPG75FOwVYUgQzu2/bzYXZ5E6aMDNz0sXICWp/l0PvKyMAa6CPXQ6cIaJP3Q5t+BNpjWTCeOgtjXh6MBSUw36yCsbQOtq893v4AVvMtFsHlPAEti5WeDkDLERfgsmKBRAFGBW0bSb+aj5dxnTzR5tfysyuhPVQM26Rc+Aw/B/tdWfC79TgCbj6KoJsoAjedQOTN5xF7WxEaj3CixzwnpvzpxHGXG99n1sJOjpkZeUi5/iB8g267ohu26dfy9n/lj9Y/lAKw3rC3QnibI4gdWgF7QhlmP3EZde5a5BS5VfV/eU4DHhrpwcRbKjGsXR4GNj2N4S3P4/aETPSK2oWboo7jxtiz6J5wCZ0oAhmNS9CqWTWatKxGcnot4trXIbqjA+EUgpDONaz+FbT++fDLyIat1REKwAH4tNgFsxlzW5PfaYHoAFJEAJZRAD5VAmDGMgJEL/IKABud5OQQIdxUFQH+bwKgsfprFABDEd+q7H8LgFR9yf/WcJ4mOV/1EYjdl/fICAIrkT8boh8rmD8bMCu+FshqH0jBCWSlD6StD3pEkV4PIelDWS3DSIwwbmO4RXY9Uqq4EJ0EiyIBo0jGKJI0iqIWtZS/6UPYoj9WMKM/YaMnYj/lkuof87m1HvfZv0D/N3xJkn8FLZ7LeO8y4VMFnQ5KYCQI+FkJn/Dxx2ppqsd8jTwXz+8nbAkfWkjktiVyvydwW+MpKAnvKMhojJFI4Ujk74mnI4mnSMRTIOLoIGIpeDG0596p2XoU408U95NcOlzdg4FCED6GGEFBGM59xCofTrJHDFZCYDAGqLkBgmi6LZkxGE3RiB2rRECcgJ5Ct9eIItB0JsyWjDOt+Z1t6Qo7Uqi6crt6UARupgjc+hV0OgH9LorAULap0ZugTdoJfUom9IeOwHicTuCZHGgUAZ0iYLxdDZtcPORbElnmB0hll1OG99WrCULSCahl0wnQARhniNN0C4cboO2SvgAXzB8boNMFaMz0hriAWeUwp+TBNuY8zEF0unQBfrccg3/PYwihAwi7KQcRtxYgcbADbRitBywj10rdOFwLtJ1cyHhzGal3liAgai5MI2w96fr/46pB6g4/1T5hj6LxgEr4tK9AXFouzp5yodblwB87nXhtcS2emFKL++90Y1S3IvRvcRaDm53DXakncGvsdtwQvh49wvfj+siT6EIR6JBwAW1S8tE8rQRNmpUjuVU14trWIrK9A2EdHCR/LQLaVpL8hfBNP0cBOE7yHyL5d1HZN0Nv/AcP8Gra/58pAMxzbLhm/AdeASCZIuexAVH5xWIrARDbPflfBEB64g1a9msF4J+QjC9ZX8RAPVaQfoJ+XA6kIAxh1WcF8qOF9WfDk4ofyFwvpA9mRg5m4wtm4wuhlQ/lNoWyOoaR8BEke4RUdJIl8l1a9PdJgA/ZkNkoY0hKklqLIUljl5Hg/H2x35Hk33H5g4Ie/yMJ/COXPxE/k5w/kXgW9ER5vILr1yCR/0/ie/4Cn0teyefY+JNXebHCC35G8k8WkmT9Z77Wet5I/tGL7xX0lO+Iby2kfssc/o2CnkpypbDKJvP3JDF7J33AbaDTSHiN206HE/8Sf+NzBCMP3YEe/agSA00uzabuxyDRYLxXDLiP5XJiIgRyfUF1CrEIAPd/1BAlAhqdgBYnTmA8jKRJMFKm0CVOZ5vhcWjF45BO4e3wMl0AC0R3Opob6JZ6cn/35nbewd8y8BfowxkHxm6Fcc9umA9kwnxYRCALGkVAf8FyAsY71ep8AeM7Ev43EnxDPcwdtPmZxFFrVMAUEch2qklCxnGKg/QVbHWp/gNdRhSkL+AVCsCzdBUPXVZ3tdZGZsPsfxK23kdh7yUicJKR4AxCb72E6H5VSLuvHte95sHsU8BWpwtP/lAJ3+uq4N+9AvHt1sM3IKNaN/T/5TsK6Ro/07bE0GPgz0aTNKAOPsnlGDM5Fw5HPS4VX8EX37gxb7YD04Y5MP6GKgxKz8HtjY5iWKtL6B27HzdGrkb3kJXoHrob3cKOoyNFoF1sNlon5aJZ43w0SitGcvMKxLZh9qcIBLdzIqBdHfwzquCXXgzfNhcoAFkUgCMwm+6lAGyjAGygAKxRAmAkfsv8zyoYZ0UAycVaBAkXJgIgJGTWDmKjCrpP9bprgWP/hwLQh+QXEbDW1WPmfQVfyfus/CS/4UdBCRDys4IFPqQqvSbED3mWYJUPYV4PfYMNl9UwgtU9kjY88gPiQ1pYVtfoL0gANsKYZayOtKRx3ytya/EkXAIbZSJzasJvXFLwElmlkn4nqQRriXUk1h/Ehr9gJG9U0JMplMmb/oENfyNFwNekbuJ+3ExwyXW90RaC72sk6/x/479hNBHwfU1olZvwO5vwu9PWKhhp3K40bl/abwp6019ZfbndaSv4HopNIxKsMQWi0ef8zqXM6nQLSdwXCa/z2M1X52yoKdt0BXoUBVvdfn2yigcSDawrCjPrR4xQHYZaxFCCx06uKhQtnYJDGIW8IwNy7oD0CSTdA7PRVLYZHpMWM6G1fhJaW8aRTowpXRYyClAEbnwfWi+6m9soWP0odoO5/SP5G8dtg3HvHphTM2E8chT67NMwns2B8cJFGK9Jp2ANjK9Y4X8iwVeT1Js96rRh/UC9OlnIJsOBapYgK35Wg9VRuNMN21qKw48e1RdgvFYHfR7F5LFiOo5L0MadgzH4FGx3stjddgy+EgduoQjceg5hd5QgaYQHbZ6twYiNV/BlrQM7K68gblgRhY386X0OoTHcZ7rPEsXa/7U/Uzr/fLPsfrcipfclhHavRHB0EdaslZt7ApmHXXj3bRdm3+fCvbfWYmj7AtzZ9ACGtsxFv9QzuDFqI7qG/YSOQd+jc8gGdAzdh/YRB5ERfRIt4nOQlnwJqY0LEN+sFFEtKxFGEQhpW4NACoEIgG96CXzSL8LW8gxszY/DlrYftibbeWA3Mv+vZfVfxerPyhj/BWyxQqi32WhIuAg2KAqAHvKY6mE3xAFIJ1zgeCUAqhMwYKjK7YYfs6Vff5h25nmp7lfJ7iW/7sPHPrT8ivh9WfWZ+X35Xn82xgDazgB+bsBUZfX14Fn8vmdY6Znpg+dbxA+j3Yz4kA2WFT6SFSeKJIj+mmK1nKCDiVtJ8fqFRGDjS6CoJZJQJLKWRDuaTEKmEMkUveQ/2ahpT5N2kUA7iJ1/L1N3kVy7LTTeQ0IL9nI/7fsL+l/Yay0b7yeJ95Owgn3EXmhc6k35uCkbfjMB15vxueZECwtaC76uxR6C29GC20MY4syacdlih4LWgtvbgkLSgmRqQbFo/jv0ZqsJikJTiptM3kpl3EiRCMFjFs+qHPfiP87cZFxSV2qeSkcwWd2dSW7DblAETEYDPUJEQKo/j4NyAFYUEBEwYhnv4inKiXczIk5me+Gxaf4wjFazYKTTbVAE9I4vwei2COb171zTKUhXNFj6AyikE6RTkL+RTkCbcRTGrNPQ555n5S6A+WY59I9p478lkVeQ9OsYCbYy2+8h8eWMQWZ/XSYGnZFYwP8dZcXfSwewic5gFfEV37eEDmF+DbSnShk38hk9KDAjKTQDjtORHIHttqPw7X0c/r2zEXR7PiKG1KjL5fX8og6v5DuQ6apHn7fK6cjJnV6ViGjKuGaPydIN+/9eZyCr/32GFtIQwoyXPq4Gtqbl6NA9B1V19Sitqscvv9filecdmD6iDmO7l6Ffi9PonbwHo9ILcFvcYXSPWINOId+iXeCXaB+0Cu1D/0RG2B60iTiM5jGn0SThPJJTcxHXpBCRzcsR2qoKIenVCMioUQJgb1MCW+tLzHFnKQBZFICDsDXewcazmQeXRElcxSz6PUn0FQXgIzYcHlDmaUM61P4SAB586QOgA9ADJ1gCEDDK6wAGM/MP/IcA3PFfCIB09t1JAaBbsLPi+JL8fqNJfDqKgAf5ucyagbSYwfzeYApQGKtLGC1mOBtX5FdspKx+UbTKUazqMSR7DIkeyxgTz4aWwOqbSLIkbaWg/Uns4m8jgVNJ0EYHSN6DBONPo8P83cf4/HFWUwt6kxOssCdgpp1UMK4um50gCfn/lse5PKbWjaZZxCkLzU7TGp9WS6PFGZKUz7XI4pJoyde1ugr+v2U2jNbZzNFnYTKOGel8nM7n00/9BfMqMrIUjAxuZ/oRVqdDXFJI2lA8WlEkWvL3taQoNP+VlZkVtzEjTorM4aB7S+Q+i1+ohMCIncN9xFgQ8yir/DQKp7gB2vrIcTy23O8RtPsUASOKhI+SPgALmvcMQoNRwFBRQFzA/XQi/IzmFOiWs6C3Ybto/zyMzvMpAm94+wM+gX7L19Bv/w7agFXQhlCwRtMFTaTo3rdHjQzoj3BfPsX9MC8XtldZed+tgvY5q/hyknsVyb+ehN/uUUN/+jG3NTR4SpaMADJFONMF2zY+XsP15cRS/v/1Omhzy2HMLII2+QKMMWdgDOKx63sU5u1HlRPw630aAX3korilSLnHjXZ0DtP3l2N1nROL9tXC76ZS7vMixPbcjeDIvg2madx3LY//sz/dZvfRzB9sPk0QmbEfTfpXISClEq8vKUdFXTUOn3Djg6UOPDnNhcl9azC6YxGt/2EMYYPq3+g0esXsRNfwlST+58gI/ADpAV8hPfB3tAnehpZhe9E06hgax51CUtJZxDa6SAUrRkiLMgS3KkdAm0qCDqBVKeytCmBrcR62ZnQBTaiMrHJmKnNaEu1nwiqVjfWYL2DG0AFEUQAiWE3CWU3CxILzgIc8QvJfFQCJAOMsAfAXARhiCYBvf9iY602SXDoB/yb/PxyA6vgbSPKz6vgyQvjRmgbcTwFgzCD59cCXSP5FFBw2qPDP2Ehp5yOZn6NY+aK5rTF/MKOyqids5XbvoKXfQ9LvZwU/SBxiFafVJLnNRqdIDJKyCRtb2jlWTVadZheIXBL2EitoHrSm+XxMtCwkLpOgXHI/GQK1Xsj1yzBbW/+Tdb01G21rWfK5NsXWehs+16YQmkIBtIxi2uQS6O0ErEzt/15qHbjeqQxax1JC1vkZnbjszMddBFzvWmyhCz+rM7evcx5fw23uxO3vQPFox9+WQTK1YWVtvQ1ac+4TxgRd4kHq53Q8dEqJ7zDHiyN4mY7gWZKarkrFAlZyuUtz5N2QG4xIJDAjSXZCzhjUJQIoARAXICJAoU+cQIFhjGjsFYFmM5QT0DOeVSKgiwh0X6z6AzTpFOxNse77A6swo9cw6Q/g8bqbjuZ+uqbp3G7pFHyWxegF/qbXuU/er4L+WR2M753Qf3V7+wM8MGVo8Jg4AVb6k14BoDMw5fJicqWhFXz8OUXjHb7vJX7Gk9yv07ivJnAfDaeo9qew9z0GG0XAfttJ+N5+DgH98xAz3oHmc65g0IpSfFbnwKZqNxo9wH3foRixg8rhn/gSbKb9B5vma7+Wzv/Bn097wzDyfEiSprQgsR1qkcpKkX22HjV1V7BypQML57rxyEgXJt1cgaEZF3F7SiYmsqH0iT+CHpF/oGPwd8gI+BCt/V9DU9s7aB3wE1oFrker0J1Ii8hEauwRJCacQGxKDiKaFCCkaQmCKQL+FAG/VhVEGexs4D4tGAOacsc3YQwQS5uy3SsArKax36sMbcaIvWbjCRcBeMkrALOJR0l+HvxA6aCbRAEYb43R+0kVJ5ntA0jou5QD+K8FgM5AJvnYKQB2NjbfsTD92bACHuLnSeVfQNv/JrTwj1iZaO2jmYFjmJVjSPZY2vN4WucEkj3pABs5K2MqVT4lC1qjcyRALhvmJYvQzQpYqVgN+JsV6IC09AoFXaFSQaM70tqx4bSv8YLrHfhch0pr2Z7Zsn2tBR43W0cHSVlLktJydibUuhdd+bhrNfRuXF7HitSD1vR6L3qwwt3A5wQ3Ejc5uBTIOnEz33+zLK+u8zNu5vf3Im7hNvWqhtaT62wf2o20zdeJSDDvdjzLbT3J38X90UriAmNCU5KuyQ/cL7TjyUtJ3rd5fF+laL7AbP8UNHED0TyOUSSz3H2YbsBH3XaMjiBq1D8EYCjM2GF0hTzGCTxOSRSBVLqHxlPofqZbTqA120UG40AHRsWuC2Bc9zr0m9+lC6Bj67MMZt+r/QHcrnGbod3DqPMAHdkM6Q/Igs8ztOsvU4gXl8GgCBhf1kL/QTr5GAc2kvQSBQ7S6stJQ8c9SgCkH0BGC7StdAyr3eo+BNpSYhGP3xzun0co3PdcgDlKXABdXD8WA4kCtx+Dzx2n4HvXRQSNLkXyjCu47r0qvFXgxpbqWkz4qZzHogQBPSsQ1m0tbPbGeaZua38tm/+f/3TdmKGbwQiPXoqOQ12IblyFuyedh8vVgNwLLnz+fh3mTq3FA3c4MIaV4K7mJzCp6zkMY2O+NeYAuof/Suv/Fcm/BC385qOZz2tcfk4BWIvmQVvRKGwXUqIyER97FNGJpxGecgHBjQsQlFYE/xal8GtRDl/CTkL4NM+jAJyjAJykANBSMg8biTw48b8qATAoAIb0oEeK7X6DIvAK8/dcNdauB8+kAPDAB7LhBN7Dij3h3wXAfhdJ3k9VetNOq+/zTxGQSMAIINN6KYa6Lxubt/rrrP5m0IswQ95iVhUB+pnbso32k9uYcIDbeJhV/gRzPCtfo2xuvwhZHszmhTBbsPq2LGKFlvHcMtjaVRLVMAUdiE7VsJGwZjfXX7B1J65jw+ohYKO6wWWBxDR6spr0dHhB4vZko+xF3ML1W2ph9nYpGIJbndb6bU42eL73dgdsffn+/qxmA/j6gST0AL73KgbyMweR+INlyfcN5vu4bgzlkm3DGOpWMGV9CD+HS3OYEz4juBzC5wbUsKJxG25zwYfbZruhkvabDqTTOf5WxoUMVtjWdHUt1jHG/Mxj/DXMZNrypCXch6/BTHiJQkARiH2UBLdEwIy6G7ZIGSkYw8ciAuICJApIn8AwNT/AUCJAx0cR0CkC2lURaEnXlv4kRXQOtE50i91epQt4i/twKfRbrZmCev8V/E1rGAXWQ5tAIZ9MIZ/GYzqTxJx9htb9ArQF/A1vVcD8mEL7jXQKkuxr+XslCuzjcTlkiYCcIKQf5fqBemsG4R9uNTFI/5Sve5P760UK8KwSGFMYd8eepQvIUn0BRt8jKgqYd9AF9LsA/xGFiJ3iQatXajBjbx22OjxYmsMYMJr7tmshIm49DN/Q2+FjmDOu5fP/45/pZ+jaKh97OzRtvw+tejkQG1eMFSuq1B1+9+6ow9KXXHhidBXuuaEGQ2k970rLxGO9SjEw+TxujtqDLiErWP0/RSv/N9DM9yWk2V6mCLyFFgErkBawHqkhm5EUvgNxUQcRE38CEUlnEEIRCGqSD/+mRfBrzupPAfBpXuwVgBzmfwpA6kEeUObJxI3Q41ZT7X8k+b9hg/hU9a4bYW+x+vOAhjJLhj5FB/A4BeBhGIEyIec+CsDdarz+qgBIBDCkY89HRICw9YduExGwyK+z+muMCJrvAGKYGvLT/aXjbxqjxBPwYeZPTFuGFumbkc7G3K5HFlr3uIA218mlnogeuWh74yW0u6UAGbdfRnrfy2h9FzGwCK2HlCB9WCnajS5H+3EVaDu2DBkTStF2kqAY7e4pRvvJReg0lZhWhC4PFaPrwyVclqIj19s/VISOjxSj88wSdJ1Vhq5PlqLb0+Xo9mw5us4pR5fniHnl6DyvjEv+70X+7yULXV8sQ6cXiBdL0XVBObovrECPV8tw/YJSBVnvsbAMNyzi+mtluO61UoXrF5Uo9OD6TYsrcPPblbjxrXLcsLhUoccbpej8WjkyFhWj6SvFiHmmCIEzeRynsqFPZKMfSREZQAHqRaG5iQ2/RzEbLxt9h6N0NhSCVjyuzX+B1oTOrvHXtPDvw5bIYxr/MkXgSe+t3KbzmE/mMZcJRFdFYJQSAes+AyMVzFjGhHi6hEQZFeBxT+XxbzIFWrOH+D0UgYynGXEYBTq9wijwBswb6QLU0OCX0O/8DsZAxpPhFIExG2BM2g59yj7oD1HUHzupZgrq8/JhvErivkvn9anDurvQShJdbP4OglHAPEIRlAggAnCw3hot2Mj8/wv/900DzPcoCPMpkE+XwZzGuHZ3DvRRWXQgx6HfRcdx5zHod9AF9DsD/0GFCJ/oQOqcOty5qhYbatxYXVuHxGcZ664rQ3TfCvjGPQK77r/Kpvv856cJG5re3tCNfN/gieh662U0aV6HjObZKC5uQFVFA35dXo03HnXj0X41GM9cOKjxaUzIOIOJzJR9E87hhojd6BL6M9oGLkVLv4Voan8eafbnkObzCsXgM6T5/YKUoHVIDN2C2Ig9iIk+iIi44wimCASl5CKATsCPccDevJTZv4gogI1W2cbvsaUc4QHdS2XfTAFYSwdApY7+lvicufBDCgCtYyhjQCgzZChtXjDtXhCzX+CD3sxO6+43HjJxx/BjpfAdRAEY6BUAcQGs9DZWfLoAlf19pONPsv8QLtmo/GWG3xSYgfzMoGdgC3oDXa5fgxOnPbhUUYVThVeQmefB7ksu7Lnkxr6CeuwvuoL9hQ3IzPdwyeeKPNhT5MbeYqLEjf1lHmRW1COzvB6HSxtwpKwBxyobcJLIqvTgdI0HZ2rqkV1bj5y6elxyNCCPTuwScdFVz/V6FLobUORpQIlbbsHegDI+LvNcQVm9oAEVV+pRSZQ3EPVc52sr3VdQIa+5+j4vZL3E7UGx04MiLy67PCgUON1/ocBBOF3Id7n4fxe/341ivq+U23OZ33vxCnDCAWy43IC3M8sxeVUR2r5agODp5TAmMtIMYVShg5T4oF9XCr0jq2o7Nvq2O6G1Xq+EwEj7CnryRxT9xdATGQfieExjHuPxngYzWpyAd6gwisIslxanAJheATBiKACxdAHqfAGKQAodYKP7GDUegEERMFvKyAAjXHtGgc4LuA2LYdz0Ph0Si0kfik8/itBgRpMR6xgFtkBXk4T2wWAUMGedhvHseWZ4Rpqr/QGf87eo/gBW/00k/W6PEgG5mKicIahTAIw9Deo6g9paisH3XP+I/3+dzmsuncSMYhj3ch+MpWMcRuc44JiKAhpFwHbXSfgMvIDAMVWIf9yBbl978A3b0s91dRj4ew2jQhWCbqtDWFvuM5+kfB/N/M9jgKFpDxpaGCJiP0Cvu+rRJKEML88pgFMa4HEXvn7diZfG1+OhXm6MyriMvomZeLRHFUY2Yv6PPYHrwv9Eh+Af0SbgXTT3fZXEfw5NfJ4mnkVjn9fR2PcbJPuvRAJFIDZkC6IjdiIy9iBC6ASCks4iIDUXvk0KWfVZHegGbE0vUwDoAhqdpQOgBWOW1hO2sTFIzuYBiqZaR1K1I5jhwpaQ+K/DCJFhuLl0AE9Zk3KCHlLTcjX/+0j8iSQ+qwYJLZ16uu9gFQV0uwiAQATgDu/6AG/PvwgARcOXAuBPAQiS+QUiMG/DHvoj2l+/CTtP12FP7hVsyHFh/XkXNlyox8bcemzwQq1fdGN9rgt/XHJiQ54bmygKmyXPFXJZ6MSmojpsKanDjrI67Cp3YE85BaKcAkEcqvDgSFU9jlS7cYzH4iTFIMtRj9Mk3zm3G7nEJRfJSRIWkazFbiGkCyX8fymfF8h6CUlbUudCWR3JyveX8HOKaj0oqG1APoUmr5pixu+4WOlGHgUot8KNC4JKWdbjPLclh9ulUMY2QcESXCi7gtxyEp/reXxdYaULxdVOVPOzHHUiNFeQQ2ygME79pQyN5hTC5z5WyEFO2G5hlu5RrjoQzY5nWJ0PQmuzHVrzVTAaLWeO/4hCwHiXMF91DsodnY1okjhyine+wHgVBUyKgE1uOyaRQF1ObKTqFJQzB42kiRSBSfy8+2CmTWUUe4QRbDYjyLNWf0AXikCPN+kC3qMIfELr/Q2M/j8x0qyx5geM30KC0n1OPeCdH2B1Curz86G9WQb9AwqZmh/Aai9j/luF8CR6Jgl/kJB5AnsboDEiaH/UQ/uZ+JxO4S0rBsicAGNKLiPHKWgj6AAGs/rfdQxaP1megDnwLOwjShAxjQX5nSuYdaQeK+pq8WK2A773lkG7sQSRvc7AN6ofbIb+4LW8/p/+2XRdW26ztUaH9rvR7Xo3middwi7a/no2kN2rXVj6hANzBjhwX7daDGmZh3s65+CB9pUYEJ/P/J+JbmFb0D7oB7TyewfN7QvRxPY8GtueQiPbbKSazyHV9hGSfH9AfMBviA3+A9F8fUTkHoTEHkVQwin4J+fA3oiETyuiAFy2RCCNLqARY0DKSZiJh6joO1Svuh7zGy3hjzzYVOyIT6xx97A3YYa+Ci3seeUCNJmcI4SVqbl0AYYfG4HvOBJ+FG29dOpJtvcKgOoPEAGQ6i/RYCBfIxikXiu9/4b/ZOUotKAnKTDv0G38CH86mdbttmPTUZI334ltdAFbL7qw+SJJzeUGOoK1JPvv+VwWEIUurCvi8jL/RzewidhIR7CppB6bSz34kyTbSeyudGJvlRP7qxw4XOXCMZLpeLULJ2vdOMMMeJYEPsdlDnGBVTlXbsPOCn6JIpCn4EQBSV/A6KbA6pzP1xTw9QUUgLw6ioa4CuICHYfgvJBcQGdyXghe6sa5MjfOEtl8fKaUolPi+RfI6eDZxFlZL3PxNXxtiQiEm59FIam6giIuqxxOVDkbUMNtO1VzBa9sr0Kjp/Jhn1AN7a5aaLfUQL++FFrnXOjtD5Ggm1kAfiNhScZUGS5klY5/iSLwFMn9KGxRdAJyxqFyAWP+EgDTGwfMaBEBOr04ikAij3kyRSCVIt5kMvRm06C1elT1B+jt59AFvAit+0LoNzJy9PwA5m1fMIfTBQz8lbmcbnPMRph3b4cxeQ/0aYyiM+kEnmS1nseqLUODb9MFfMJ4s1zOGnRDrgqk76ALkPMBDpD0mVegiwPYxuf4P2Ml1792q9uU6/MpAIxwxvRL0O+hAI4+CW0IyU8XoFEE9H5ZFKMzsA2lg7q3Gs0YwfuuYwTg/vyaRSHuZYpnn2qE96uCX+xzMAy/5Zpu+4+uE5CmG1p2SNBo3NG7EF1aVKBP1/OoYMOoKb6CtUvr8PZkB2b1rsfd7csxrHE2Zt1SjTFplbgzLhc9IzLRJXgj2gZ8h1a+dAC2RUoAUs3ZSLHNRBKRaM5Hsu8XiPf/DjHBvyAqdD0iIrYjNDoTwRSBwMQz8EvKgU8qRaAxc1FaIfNgHsxGF5gJab2SJAbsYUPYSnVfSwewkg3gW+jhn8MIXwoz/C2KwCKS8yU6Ae6M4CetzsBAZke6AFMm78iZetKhpwRgmNXDL/ZfQCHQ7X253p+QPgI6gKvj/74yinAvP0sm/jBDhtBthLKhhK+ET2gmWnTcia3H6nCgqB47WNW3XHawwjuxhcTfWCBwYiPJv4HEX0/Sb1CkZ/UnWTaTNFtImO2srDvLGSFImP0kfSZxkKQ/XOPEMeIEq+pJLk+zimfThp9nJDhPcl+gGOTy8UUS/BKrvCBP4KAA8LWFJLuQXpDPWJFHSJW/ipwKqeoUFBL/HIl+lsimGJ3mNp4ulmU9TnGbsy5fBR3IZbkSlBsnCwUeL1zqcRZxivtBxEGEIafERZfgwMUKl7pvRLXDgSq6ktPVDXhixWXEPMQsO4rE6E0y3MCYQBHQOpAArXdacaDxF1BTihNeZ/x7AXJOgUwa0qKmQ4u8lxivRgUU8aOGUQiGcjmUAkCHJyMD8aNgSxwLI1lGBu6hCDAKNKeLaMVI0fZJGB2fg971FQrQa4wCFPZbGClv/wrGXT/CHEwRGkERGLtJRQFjyn4YDx+G8fhxGHPOqihgvFYC/b1KGIwCalRgDYm+mW5AOv7oBIx9DerqwvJYk1OKf6NAfMvHH9ABLKplpOB7ZxTAuJ+fN5YCMIy/fdARisAR1R9g9j/N7bgEv3HlSHrShRuWu/ARj82KinL0/L4EPgOcCOhXYcUA36Rsw9D/o0lBwzXNzxMb/ArGDnTi+pQKvD73PJysGBcPO/HzK268OroOD93oxLiMYkxscR6zb6jFKL7u9uhzuClsH7oErkeG33K0tL+LZkoA5iLFfBzJ5iNIMGcgzngCCYwCcb5fIiZgBaKCVyM8bCNCGQWCog8gIO4E/CgC9uTztPwkfuN8QgTgIgXgDAWA2SiBByBuhzXcFsUYEPUDHQCrRDitG2OAEUq7yBggk3MMIWrQ4yQ/XUDAg1zep3ryNZnM4ysxYDgJPthL+P7/vQD4iQDIEKBEAApL0Mv8nvfoNpZDD/sD9rAjSO+6H1tP1TH7UwSYfzeTIJtlKZW+2Kr0G0n4jaUCkp+E20ribyXxt9Fy/0nsIvZWeXCAFf9QjZwA4saRGpclALVOnCLRT5HYZwghvyCXx0gJgBIBSwCUCPA1+XxPfq0s3YRl8QW5JH4uCXmh3KryQv6zpQKSX6p7sUVwCx6coHAdp5AdY2w5XuBROJbv9sKDo3kC97/gOJ8/UUCx4HtO8/1n+fsv8Pfn8zuLqtwod15Bpace6+iWer5aCv/hddDuIHrS1nanE2hLwW/1Jwy5CEwj6RN4n9WclTqODi+WxyBGziN4QA0PSoegETVKiYBN7jSkZgpSAGIoBLHDYaMIGEoEGAMbUcjTHoTZcgaM9Fkw2zPSdWZ76f4q9BsWQ7+Zx1X6A+78FuYAGRVYTYGSUQFrqrA+LRP6IySnuIDnzsOYX0A7z0r8EQVgGV3ASlb+P5zqrEHjT491mzERAhEAuVqQXGbsewrFR4wNix0wn6+F+VgRjAdyYDAG6KNOQBcXMJC/f8BROgC6gEEXYBtVjMhHXOjysQfPZddhTW01nj7qgM/USpi3lCPiVjrpmDs9Nt1n+LXk/h/8GW/Y9ETcSOs14TYneieX4vjeatSzgmSu8OCLGR4838+FyV2qMKLpBTxxfQWmtCjH8Hjm/8hTuCFkJzr7r0O6/VsKwBI0pQA0ts0h+R9FgjEdceY0xBpTEWd7AnEUiBgKRXTgCkQE/47QsM0IjtyFgOiD8I89Dt/E07AxDpiNLtH+0w2kXoKZco4NIEsNsRnxe3lgN/MAr+MBX0krKCLwJav/Ulp/2riQhST/y8Rc4glW7UdI3OmQefu6nLxDF/BXX4B9qJfs4gSE+OIGuG6TTkLClwJhFwcwTp34YwTI3AKJFrSOwbSl4R/wO1ex0e2FPeoc0jvlYFNWFbN7FXaUkPylzPaljATEpjILf1d8kp7Vd4eAhNhF7CUymcePkPxHayXzk3g1DpLfgSwei9Mk+Wnav2za+wu01LkUAFX5HX8T/yL/L+TPq+OS4nGpWiDEp1Dw8y9USdV34Rzdxlll2y3rfrpEKr5Ub5KfOFEoRLcIfphO5lCewI2Dl7y46MaBXBdBwcqVdW77BQ8hSz7P9YO5/C3E0Ut0CBSJbIpIdtEV5JZeQTH3QXmdAx7+pgt0M2M+v4jg4dXQ+5IwN9BKy2Si9MN0AVugpVHs5TJwSSRn/MK/pw/LWYURMmPQ6hC0nMBwywEoERjCtjKELoCikECHkMzj6I0CJqOA0eoRmOmzYXSYA6PLizCuXwTzxreh96Lj6E3n0fc7km8lo8DvaoKQcTeLzxS2v+kHoD9GF/BMNswX6AIWlcF8t05N9DG/5/b/5lYXFDW2kPg7rFEAQ64oJALwOx2BnE/wmQPaOw4YL/N9T9BFTKfo3csYMIbtfPgJuoCj0CkAukwQGnSWToQxYKoTGW/WY+LuOmx01eB7HsPQ+XRNtzgQ2L8EIc1mwdBtb8jFfP7Hf3xtqKb5bIsKuBXjbz2PoR1rcM9NBaituILa/Ab8sbgB745z4ImbGzAxoxIjU85i3o0O3NeoEgNjinFr2DHcELQdnX3XIsNnGVrYlqCx8Sqr/zO0/TMQbzxI8t+PGOMeROkPIto2DzG+HyLK71tEBK5EaMg6hIRvQWDkXgTEHIJfwgn4UAR8UhgHUigCKSIAVNpkxoDEYzyQzGGxrAwxG3iQV1MAqNIRy1iJPyEZ3yMxac+DFsAMnkc8AzPwcag5+zJ3P8AaEjRlRMCXTsCHLsAmnYGs9D4DvCIw6K/nrgqArgRAOgLlMx6GFvgEXcCrjBpv87s/ZgxZxwaYCb/oC2jZ8RQ2H6/F4QpW8woHdrDi/ckDJWTfzsr7J5/foaq9G3uIvcQ+Vv1MEvMQSXqUAnCcxD9Bwp8kibOIM8z555jjz7uYz2mfc13S8ccMr2y/2yI8iX9JwNfn112t/lbFv8g4IXZfKr+y/MTZUn5uMV1FsUshq8jCyctXK7xV2Y8QBy65sD/XScjShX0XBNzu8wL+zhwP9pyrx+6znr8hj895sC9HBIG/7SI/76IIAeMBP/88XUYenUdhdT3qautBrcTzqwsQc3cBbH1Ilh5V0DpS+NschN5CRIBOIOVz6AlLoMcvoAgw5kXN5PGfyiXdWdRErxOQfgCJASS/XEUomscxdjBdAJ9LGkk3yWPZaBLMpvfDaPGgEgE9g8ezI0WlK+Mjo4B+E7/jlo8YBb5mFGCBGUIBGsmCM56F554dMKfugz6DxeiJU4wCOcoFmG9VwPiIlv5rpyK4zBI01tMN0Ano292qD0CjIMg9B4wVfPwVBeB9uoYFFIBnK+gq8qDffw7aOH7miJN0AccpAkL+E4wAZ2AOz0PAvU40fdmB239zYS3FfSOPe4fl/M6hVQgbVIfANnQuPhHb5HT+a3n+3/zpnQzdv6hp2Aw8Svs/uEUZ3pmVizo2xNw9Lvz8pBuLB1VjZpcGTGhagVldS/B42wqMT6hEv8hC9Ao5iOsDtqKT72qkKwF4F2nmQiUAyvqbD5D89yJan4Qo4z5E6NMRaZuPaPvniPT7HmFBvyI4dD0CwnfQBeyHX9wR2EUEks/SCdD6JIsA5PLAnaMAnKIA0H7F7mYFEBewlged2SfiOwoAG0foUpihb8MMWcTqz4MZxIMqZA2cqVyAulgHrbw1IsCK4TsKJqPAVQFQE4TEAfgI8cX+D4Zml76C0dZ7/CarOKHJ59Fh6MEL+X2f0QkwCoT/ATNmL0XgNFq3y8aWY+U4SbLvq2jAHhJwf6UDe1iN99Q0YB8b/D5m8f0kfCaXh2uE+CQeK38W/ydW/7RTKj6rPZEjnXwk/yWX1cmXLx19JH6+wCVXjJGhOe8QneroE8tPUVDkd5L4TlyodKmOuXPlVsfeGVb8UxSAk7TnJ0n8E7T7x5nfj7HyH2HFP5InpHWxipPkrPa7Lzix+7xLYVeOgM7lrIugqJ1xYecZCtuZei4Fsk5k09kQe865lBCIKzjCzzlxid9b0ICzFJucUgcKuG9qGFFkxOC1zZUIHXeZccDFXF5Ci55DEaDtbvoH9MbczykUXLkPRDxdnlxwhC7AkJmCan7AODUsKH0BpkQAIX80HV4Ml/GD2Hbo+EQEUifA1oRRoCldYQu6wzaPQW/3FAWH8aKbjApIFPgARu/PoN/xrTU3YBhdwJiNMCZKh+AuaIwC2kxW6KdOQ3+B1XtREfR3mec/rf3rBiPG7yT8Rjcrv0vdY8DYLALgtgTgG6d1c9LXGAWeo/N5vBD61POMGvy8kRSAoXQBgxkHBtJpDKQoDL2IgIk1SJpTjeu/dePLvBr86WQh3lUO24PF8Lu1BsE3y6SgtkWG5tPpWpb/N3/mPabuf+X6hA/x5B01GJqcjwNrXKhnQz36Qw1+eLAeC/pUY1q6GxMT8vHarS5MS6vCyOhq3B52AT0DM3Gd/zZ09P2FEeAbNLe97xWAuXQAM0n+KQTJr49HpDEeEcZEhBszEGN/kyLwNcL8fkBQ4Gr4h2yGf8QO+MUegD3+KGxJtEJJtD4iAMl5FAC6gaRzsCWehBG3nyLwJwVgIw/6GhLwJ0YAWsTQT1mV37XsuZySG/wiycqMFzhL9QWYAQ+wit8L3e9ukpu53o/E9mWDsA+xKr7MDVAYROIL+WU5VMUF1REo7/OXeQV0FEFPKZExQ9+0vjecdjFiLW3ofvjGZDMOHMGfR+pwmvn9AMX0UE0djlQ3MNcTYvPZ4I/XsdKySh8nTpCwYvOl2meT/OdY5aXaX3BZ5L9K/AK3jP/X47LLqcbhFWTMXkDyFzrqrZ5+Ckq+2H8KgDiA81L9JfOrnnqPqvonC52q407Z/UJuU4HYfRI/z6mqvlj5/ST8HhJXSL/znBs7FenpaLJd2HZa4Ma2Uy5szXIrbDn5N+Txtiy+/pRbicIeisV+isGB804cuSj9BHQf3IacIopAmROVtda1Juf9WgG/Ucy2t8lstzLo7bNZqXfBaP4rncA3FIEPoSeyUsfNUR2CamgwWoYG6e7oAszI4V7yewVAEEfEU9gThysXYGtMwUijcDR/EHpruoC2s6EzCuhdXoJ+HT/7hiUwen0E/bavYPSjC/CeNiwuwLhHJgjtgfYQ3cnjJCldgPYSI8viUhjv16i5ATIqYKx0WzccXc9osNGjLhBi0AGYKygE31AYPuT/3qAAzON7vDFAuzvbmhQ0zBIATc4UHEAuDLkAv7GViJnlRKcP6zHvZBUO0gG8k12FIOlH6FWGoAEF8I288wr5fM+1LP+//hmajQbAWOLrE4NRbffg8a61uKd1MZylHriInW/W4qvRVzC3hwNTmrnxcFoBXu5QhwcSXBgeTgEIzcZN/vtxne9WdLT/ohxAc/MDCsBrSDHm0gE8SvsvAkDS66OJUQjTxyCUQhCqz0IU3UK4/SsE+69AYPBaBIVvpgvY7RWBY7RtjAKJuXQBeUoIbEnnYYoLiKf9ittDF7ANWiQrQzhdQNj3JONXBA8aRcAIeYMCsIB5/XmKwNOs3Gwo0hdAAhsyL0AyvUzvlZN8ZFRAEV0qPx2ADP9dIwByLoDmHQ3Q/K2+ACP4WeIVNSyohTKC0AlokZsoTEdVHGjW7jj2HnegsK4WXOCkQ6o7M3atVHo2/joLZ1i5pWdfkZ7kVtXeO6RX4G5AoaceRW4Z469HiUsm3RBuGeOXdVnKRKB6FDspDHUUiFoh/1UBEPvv8tp+gQzhSdZ3q+p/tTNPyK8yPpFJq74/12vtc+pJ/gaSvh7bSeJtpz3YStJvPe3EZpJ7C7GZZN90wqOw8bj7bxzj88ec2HLChe0nKRp87e4z1k1kD9ARHKLAHL9Et5PvxPnLTuQxKlWwUddwP036oAD+A0mam0mOzpehpx+jCGyC1uwn6I3koiPvMA5YQ4Ommh/ATB91H6v/eOuEoasRIIquLpqIFRGgq0sYxjg5GmajCTAaMzqIC2j5MF3ATGh0AXqn561RAZkgdCMj5S0U99uXwZAOQXEBo9jeJnA77t0B/cH9MB49CuPJMzCeJ3kXsIrL3ABGAdtXJPsPFIBfWPnXkPR/1Fs3Hv2Nj38mljESfEwBWEwX8JLMCqQAzLgE7T463THWpCBLAGRYkCIj/QCjSxA9zYM2b9Rj6s4aHGZ7WEexj32XAtO3DL4ja+GXSCEz7UtM7X9wN3FTs4XoNnNbjN/NeKr3ZTzSrBKvjypSnX+VJ+qxnvZ/ab8reKKDE5Piy/Byxyo806QWk6MbMDS0FH0CT+Mm3/3o7rMNHWwUAJMRwPwQacYbFIDnkWBQAMwprPwiAGMQblIAjFEINUciRL+XYvAUwn3eRJjvt3QBPyM4ZA0CIzbDL3In7IwD9rjj8I0/C58EigCFwEjKpQBk08odpwgc4EGlCERttSpv2EpGAFrE0C9ISNrEkCXQQl7n8mVowc9Zvfdi3f2nk8A86H4yKjBJ5XuNFl9j1heyK9L/mwCMIsYoEZC+AE3mFdAFGAF0AUEvUgRoGUPep+h8TUfyNbQoxpOYgxSxArTsmIOs43UoppU/7aSlJ5GzSVqZxHPe40GuEJ1EzicK+PxlPpYZeYIyopwHucKLSopBlcDVgAq+vlI9x/85G1BG0lyd4FPMGFHEbJ0vnX9V3uG+cmuY7wwFQA3rEWL7j5L4ivz5kvVJfFbmvRSA3arq084zy+8410Dy15P89dh6qh6bsjzYQEKvP+Hm0oM/SPY/jniw7rD7L1x9vOGoiADFgWKwha/fzvfupIjszmY8oiM4SCE4yphxim4gh1HkUpkDFTWyvQ3oOKuA5CNpetAitz8Po81eaC3XqntDaKkfQUsSFzCP7YDHNvoRkp4uQPUFyIjAcC6HwLqYKAUghsIeSwGIG6xEwEwZA6MRHUPaZMsFtKIIZDwOo/0zMDrzM7sthO2GtylASxkFPoehOgRXwRi+BqaaJsx2N2U3zOkHYD52EuZTZ6DNYxRYSLF6pwo2uXbA1y51lyFjVQNMGf6TC4lQEPSfKAC08XLZcP1tl/dKQaXQHyuAfn8OXQYdz4gsaEOyrAgwiJFgMJ8bfQkR99Wg+csujFhTiz0U/cMuB7r8zPePK4N9hBsh7X+AZgvaZmp+Idfy/d/+DM1MtxlmfitWs0UDqvFIaiW2vFMGZ40LuWuc+HWqB2/39mBmmzpMT67A4m4uPJbkwcRIFwaFXEQf3yzcaNuHbuYWdDR/RYb5LQXgYwrAYgrAPArATEsAzHtI/vEEq785mg5gDMk/gSIwCcHGkwi1fYyQAIpA0AoEhKyDX8QWWpkdSgR8Yo/TCZwh8c/RvnEHJ1IJE7IoAEeo6MyGUTtp/TbCjFhNEfgZetgyVuPPiA8oAG8TCwlGAVZrLUg6BGn3pILL1Xz+GQeUCAwn+Qf/FwIgw4d0C/4SBWRIcKqaF2CIsAS/wO9YRAFgNpXvjpQLf2yAD6OKL0WraYfjOHTYgfIaqeANarqtELxUkbyeJCehBYrUHlTzwNYQtUSdQoN6XMMK76BFFtSo5yxUOfheh4hAA0rrGlBCAShmhCugC8irknF/mcVXr4b5ZFw/q1iqP+NHoYsCwEbkJX8myb8n14ldFxzYmePEDtr+P0nSbcQW5vxNp5wkv5OkdyvSrz1mYc0RF9YcErjxO7H6oAurD/Axl+v4eP1hCgYFYT3FYPNxOggKwbaTTgoBxYZCcPA8RYDffZJOJKfgCi5TpGocVVhxrBZhw0ug9ay2Zgu2ZUVs8yddwEpojb+Enszjm7iA7UCuJfC45QKi71aTgwyKgB45jMdiAB/fRYHgMkZcgAgAhSGJri9lPIwm90CjC9BaTLOiQMZs7wShV2Be9zpdAN3kLXSVMkNwAKPm0F9hjmLBGc/4ee92GA/shSkXD3n8JDSZIaimCcsZg7UwPiO5Wen1HxvURUS0VbT9jAXajx51yXD9U4rDEmJBDbTnSqHNkn4AFruJbOMjJfefZvSguAyWTsEzsI06j+AJVWj0jBt3fOPBWopkNtvF+L1VMGZUwXdIA0J6Mpr4JeWbhm/6tXz/tz9TM4fqup+nT+J7ePcWF2YkXMLFXS546oBjH9Vg+UQH3rjBjcdauvBMegVeSa/FjHgXJoTVYmBgPnr7HsF15k50MTeinbECbYxvGAGWoon+OlKNF5FoPoFY/SFv598EJQCCMBECYzTJPx6B2mQuZyHE5y0E+/4Av8Bf4Re8GvawzfCJ3ANb9CGYsdwJ8VTAhLMKZgIFIYE2Ke4otJj9rLg7eMDXUwR+pQD8SPBgyaiA6g9gFAhaQOI/rzoEr44KaAHT6AQkz9/LKCAiIMODJLld5gfIFGAhvyyHWnMG1OShUdbrZFahzCuQK/9SULSgpykw/PyQVyg870GL+JQNjxUjhnYxYTdFTEYHDuKzb4rw3fel+Pa7Mnz7Yxm+X1WJ74hvfirH1z+VqeUyYvnPFVi+sgLf/1qJ73/ja7j87rcqheVrLCzj84Llv/P5tTX4bl0Nvl9fje83Cvh4Uy2+3VSDZVxfJks+/orrX2yqUvh8o4UviM82VOFT4hO+9yPiww01+HCToBYfbanDx1vruF6HpRtq/8IHfM37G6qxdEs1vtxbg7WnqrD9LMXhcA1WZzqwYp8Lvxyox++ZTqw9WIs1BxooBnQNRygCxBaKxvbjLuw6xUhAEZBIcISxIyu/HueLGGMqPBREYMr7JTD7VcK3ayXteQ4JeoCWXa4p8D301A/oCim8Cc+rk4b0WApyDI9L9DjlAkQADLmacCQFILI/n6cAxEqHIONB4jAKiLgAxsDGPJ5NJ8NoKR2CdIntGBk7zoPZ7VWrQ7Dn+9D7fAnjLsbMwSsZBX5TZwxa04R3Q3vwADRGAe0Jtsnn5IzBInUxUV3G+j+n/f+6AfpyWv7vXdDk7EE5d+Drehif1lsCsJCP51VBf7IYmpoVSBcwhuQfQVcx9KQFCoDP8AvwH1+BxjMduP4jN94/x0LtcuKFs1UImlenplcHDbjAInSjx2bYh17L93/7owOY66fFYXL6aixu7yDJc+Au9MBR2IB9i6rx9cg6LOzqwaONq7CgixNzm9biwRgHxoVUo7//JSUA19t2oLOxAW3/EoAPKQBvUABeQqLxFAVgBqL0yRSAiaz6rP76KFb+UQjWRyKIcSDYmIAAxoFAvjbI/j4CAr6Df8Bv8A3ZBHv4dorAPqo6q31sFg+cjAKcZhzIVjASqIyxh3lg9/IA82BEUpkjVjGL/0ABYIUI/VBFAYMiYAS9okYFjEA2lADmPf+H/3YCAdbIgOknIjBK9QlcJb8aBVACIBhJdzCGmGDFBxEBEZKAx1U/g4iAxA4t7H1o4Z9xW1Ywk7Kxxm1RU5ntFDGfeOnIJJIuwN6kAL5pRVwWw55WbC2bsME3L4XZsgxm6zLY0ssttPWinZxGXKYu1CqwdaiET6cq+HSuhL1zOexdyuHTlctu/H93/t8Ln+583fX8zB7FtLbFXBYp+KjH/E4+Z7upBD49+fm9+Bm38n2E/bYq2PvwcW8+31uW8ny5gqz73FYK+x0liBl4GV0euowpH5fgw90kPGPPqr1u/LyfQrDfiTV767CGwrCOrmADXcGmw/8QgSw6AToMEQGJA6cZSS7QpRRXN+Ag22LCeNrqW6thyIVHOhxQpxFrzeR8AebzJAp8Ah1eHEkbyxgQQ0sfNcErAMO9AtDfgsQBEQDlAijsiSPpAsZSSCbApBMwmj/Az2a7SJ+lXIDZ5WUY18kMwSXQe38C485lMPqzwAzmd4+QuQEbGQWsi4doDx2CxiigPSMuoBDGG+XQ32W2/8gF8zOS/itWfrkegMwClFGCLxkJPrEEwHyd/3+RNv5puoAZ+TAmM+6OFRdwFtqwrL8EwEYBCBxXgZRHatHpPTeeOViNfLcLXxfVIXhxFbSBdQgZVsWCSZdq2OZey/d/+TM0w9Q1c3ms3hHzu53CokZ1+HJSAa7QPlbR1u18ug6f9Xfg5Q71eDy5BO/1uILZKQ5MjqjDyMAy9PO7gF4+h+gA/haA1sbXaGaIALxFAZiPJOMZCsBMROoPUADuoQCM9QrAaIQYI0n6YQjUCcYCP+Ne+FMEAn3fRIDfcgrB7/APWa9EwKQImDGHePAk+2eRQGcUiUwujdgTFIhDPOi7CGbvCGZEEYGw71iNvyAhKQJB75D8PJCBL5Gsc4jZxGPWzD45xdd/siK06hRk1hcR+Jv0/wSFwVfOJRjrPbtQJhbJNQLkIiGPWf0MwfyOUMaO8LesE5WivrSmLces57ZupojtIvazAVK4kuRUZ7qaFB7s1HN/ozEbQNpFmE0vwianRTe/BFsLPm5JtLoIo5V32ZrLNpdgZuTDTOeyzQXm5POsYszLGfyMjAtecL2tgNWlbR4rXD40LgV6uzwYhN6e1rU9lx3zWWkLoAk6M5N2ZWPuxizeVSDrl1kZi7lkZqWw6NdXUDwE1TBv9cB+uwvBfUrQ/YF8fLC5HGuPOvDLbuCn/dX4lWLw+wEP1h1wY8NBisAhEQE3RcCjRECcgMSB4xc9yC504yKjQKXzCh7+nGLVv56WvBJGB5kbINco/ENNDtKT3oEWT+cllx6PfYwCMNU7JEg3JycIRQ5h+xlAyF2H/+4LsESADiGJIpA8jvucBaDpfTBaMNrJuQIZT8Lo+Dx/5wL+tjfV5CCzj5wnsFxFAVOuGzCSrnPCNnUdQX1qJl3AMcjFRPXneGwWcB8t5v5ZUgPzAzoB2n39S4+C+aVLOQP9Y0IcwOv830t10J+1LhJi3H+JEeMcjJHZ0P8hAOaw8wgZU4746TVo93o97t1ei3MeN/Y76hH9yWW+zoHA0S7Y0uZDM/yWG4ZuXsv7v/74v0hdt+1P9x2CT7rXYnFCJba+Xoh67vDS9cxp0534kLHguVb1mN+6BvNb1NH+e3A37f9Q/2L0teegl2kJQCd9PQXgZ0sA9I+Qpr9NAViAZHMu4vTH6QCmUQTuRbgx7h8OYAQr/xBiKPz14fA3x3J5L3z1h+HvswiB/t8hIPA32CkCtgiKQNQeEv0AheAYCUR7lECisJqasVyPPkGS0YZFiwhs4YFfx+q70pqqG/I5s/lHFACKQOBCktUaGlSTeZQISGfe1H/0B4jFH+PN/dL7L9Z/+F9OQJNpxHI/ABlCFMcgU4T9mSFlnkHgo+psQS1kLr+bQhDG6hTxLhvex7BFLoOPXB8wdg0b7DpoCZugJW2DlryToI1MYXZL3evFnn9cxJO/K43VJe0g9KYHWfmI5nyuuUyQ4XrLQwq6QB5ffa6V4LCF1hb01oxTrQ9SKIj0Q9ayzQEFo02mdS0/Wmwz46Ba6m35fDt+T/tMCoUsKcIdDsPsyGPQ4QTMThSvzjkwu55ntaQIdWel7iFnqNXC7OlB5B2lmPxWAX45UY2Vex1YuceN3/Z5sIZYu9+D9ZlubDzkwZajIgIu7GQc2HvWjUPnPTiR58LZyy4VBTLz3Ygcddm64EknGRFg5m5J4snVh5OXksgyRXgeRXY2CT5djQYYcr0AdfkwEYCB3P8DFIwob1+AEgFGASUCoyi84+kC7mYUuM8bBR6D2e5Z/q4XYF6/CLqcJ9BbJgdRdPpJFPhFXVLcHLMZpneGoHIBM2WGIMn7IoV0IUXyDebzt2otEfiY1Z5CoO4z8AlF4CMKwLsiAFy+4lDzAbTHSmBQPPWJcqUguonhp/4SAH04BWBkKWKmVKLdvAYMX0fXVNeA/AYPuq3g+ya64DPGAb/OP0HzCd9v6D6R1/L+rz9Tt2UYNnvhbeFP4LtuHiyOzcPlrfVw117BJdqVDZOc+ID5f26aC4vbujCvSQ2mRdVjXHA1BvsW4nafM+hJAehubLcEQKcD0JdRAD6mA3gHqfpCOoDnEW88iWjjYUQZ91MAxiPMsKp/ECu/CIC/YQmAnwiCMYZOYCLsFAG7uRCBdAJ+gb/DHraJ+X4bsd+KAzGMA3GsmrGMAjHZFIVTfJ7qGy2dgn/yoLPSRpJo4T8xBiyjCFC5g9lQgqjkgcx1gWwsgawYAbR6/t5OQX/pFJTThi0RUJ1+V0VAOgflfgDqNGIKgR9FQe4NwDhgTRCSE40esNyEjDQEUVxCniHmwQidDzPsHcjVgbVoilHkVzCjv+V2/8Dt/pkNke4gjpZSXSF4NeQqwepy4Mm0mHIJ8BRWulTmzRQ6iNQNtL1E4w2Qy6TraYL1FAf+v4k8v1FdyttM28SGzH3WdLOFZpvoIrhPWmymIGxUkItwqGVLL7zPWdhkLVtvVtDSKVYZXGbQerfbTiHYSUGgSLWjQLU7oIRB70Qn1olVqjPdR3c2YMYK7RYnfO6oRbf7zmI98/+v+6qxal89Vu2ux2976AZEBA56sPGw9As4sf2EG7tOy1wBKwqczHPjXAmjQN0VDGdxMvuQLHQfeltm7dY7+RtJwpRPub/eUCcKGXK2YDQFPYqOTl00hCItJwdFyv0FrRigR0lfANdjBnjnBkh/AJ1CqvQH0NWlMQo0s1yAmfEEXQBjY/f51nkCvd6nCHwB/Q4ZFuSxG7IGttEbYE5k25wsfQFsfzPEBdCZzsmlraeLmk8ReL0a+jus8B/IOQAUAEJnNDCWeqw+gDf4+FXpB6iFNqsUxoOFlgCMPqf6AfShp1QnoCECMKII0ZMqkf6UB/1+Ypwq96Ck3oVxWyphzmCsGFmFkDsYiQPSCg3NlnEt7//64z/7+5hBrqmNvsVK2vy3G52DOx+olxNCXnNi9QgH3uviwsuptVjS3oNnUigAEQ0YG1CJwX4FuM3nFG6yZaKbuQ2dDBGAlRSA5RSAT+kAllAAXkOy8RISjDmI1h9FpPYABWCi6gQMMcX+DyXhRQAEw7zLkRSA8VxOgt2YSrwEf/9vYA/8FT7Bm+HjjQNG9FGSJ0tVfyUA0dl87iQPqjxPkYikzQ5nAw77lXb8B1bkZcznbChB75H4b7L684AGkJwBTxMyP4AioOYIkMSs6JovSW1nY7CP/UsELAG4KgLeTkFxAjI06CfTi+WKQYwD6s5A4gRmq4uH6CFysVJasrDXKEj8bu89Aoyoj/hbPuO2skHFfMnGy8oSu5xW9jtWtB/YKFndkn6kEFDEkgTWY7lxh9wbQU+hm0j9mc6Bap/yo7WUx4TeeAXFYKVaWrCe05r8bCHtb+hpfJ1MsxXIiTf/gFzn32j6G93GaooEBaklnUtrClJrEQeKQisRFDqu1n/SMtOxtKX76HCc0YFC0JVxosdldeEP+y3laHdfFlYfd2LVnjr8vKuebsBJEXAzErjxh3QOHnZi8zGnmi+w+7TME/BQBOpxtqABeVUufLCtFr79amG7oYoxJYeiREfYjE5Pbkaibj7yIvfh02wLJG609ANQyOX+gxHDlfWXTkAtsh+fJ6L7sq304+sHWMOC0iEoUUCmCasOQRaDFhSS1nSIHXgMu9I1yhThm9+xriF425fW5KCB/4ev7wCPonq/njuz6b0TOgTpvfdepXcEpRelSFHpSi9SRFHBgqgINhRBBARRRAWVoogU6T2NJKRnS8L5zntnA+jv/3w8z3lmd3ZJsjv3nPec2+ZrWAP5N+i+ABaeCSdgTKbTmsG2Ofsa1Iu3YCyhY5Hbjr+aS7IXwNiQD+OtAooBSc8cb64XAXDxPRSAJXQ4s+7BnMT/M5IxYug1CgDbt9j/vpfh2/8GwganIHZkDh6b7USXj93YdtuJDDqA2Sey4UtXYA7Mhr8MGYa3dFlK9fwv7x/+U+bUUBWPNbVPYlfVQmxrexOezCJ4rtJ+zc/Hnp4uvFmrAK8k5OLVKi7Miy/AhFAXngjIRG/fOxSAf9DKOoEm5n8F4H0KwEaUV+tQ1lqBkmoBYs0XGAMmI8piDLCG66HAIHMgHUAx8QV9GQMGMQLQBajh8BMnQBGw1Fz4+m5AYICMDuyHT9gvdAK0ptF/kfS0WzHMXLG0ShQCJc4ghhcgijY2klVKiwAbcCgbewgJFvwejOCNPLJiBK1ktV4IS8byg+gEAklamSPgTzvvxyogIqCHB4dCdgWSIcL/6RPQTkDigDiBJ+0IIf0JettwGSJkAwphlgybD7lvgBHOhhTBvBrxMom/ho2TVSXyNRjRFIUY/l2xb9MlvMPPQMQRJd61EU/3UNILPlY8WqXoJuQOyaU3Uyzeg9zWS/FolLaheF6V4WNBOUIqpWzHXeYDG2U/pO3doifVFMPQxw8oFh88eG6U36J38LUq0bFUoiDJRJzKFI7KFA6ZmSfiUGW/7SZqMNLU+hVGXYpw/X/gaMwK1pQVuwUbeOc89FmUjEPn8vDFUTe2UwB2/UZXcMyFvXqkoAAH/6YInLVnDsrwoIjA+Vsuvb/AmbwixA1JhqNdHmPHHf4etoHKdDoVKJil+d2VlPUBL7JdyHDgBG8/AK+J3GZM31uwB79zkj76cQpEN76nG79vikGJXt4OQRkVGKI7BI2KYxi1eA2rsjDUoQtosACqKduL9AW03qgnB1ndPoHZY4eeIagGH2Bmt0cE9N2Gn2VEep7tcg6F6iUK4bK7MFZnQq2jxWcckEVA6k2XXf1f43GtSzsAYwldwuxMWFP4nY25DTXsuu4IdPSj0+1zGf79RACSETcyGwnP56P9By68ciGfAuDGpmsFCJYbj1AAgoal623RLOP/s0+gMtVrFaza+LjedXxVxonDU9JRlOdBwa8unGb+39nBider5mNjNSdWlXNidowb44MLMNgvA70ct9HBcV4LQGPzMOqrAxSAXV4B+ACV1NuoYL6GsubLFIBFiFWMAWoaInUMGEUBeFKPAARK9n8gAn1Z/QdQAAZrEfATEVBj4cP/Y/H/+pqrEej/FXwDD8IRdhSOyF95IdkIYmk9Yy/BoAAYdARG9FlefF4AioCKOELS0eqG7dUioLQTYOMOESdA8okTkDhAEZA4YDAOGAG2EzBFBEhovRRYOv0e9AfYfQLKnwiQOCCP7X4BuTOwKXcG1qMDrCJBEykCFAJ9r4LnCQpN+Fz+XfN5pLUMX0Cnshj6BqFyF2DvXX0dcp8DHvVNT2OZP2NZfeLW4uFNOl+hMLxKrCPk8VoKhryH7y1BYYlfqyF34TFoj2UtvV5PH8/3llxH8Xj1AVQxyrxGYbChH5ddT8EgyryhCWaWewdWeVa/8u+RdBQSioSZsI0uggSU/f5lF5+qjC/VGElq/AijNkWg7ln41b8E38bJ8GmVi9AuGVi9K5MOoACf/+rGF4wBX/0u0cClhw6/PeXEwTMuHD4vUcDDKFCIMzeBf1KKkFzgQfsFd/XmpjIaYNQ+TeH5mZGHbkdEruQae1JQDJ2XLBPW24bxekTyekX05ndM8kd107Ciu8IhIhBHEYijCMTz9VIUgTJ8b7lheljQqMSfUWWKPSwok4MaLYXVnN9ry9dhtX0bukOw22ewelIE+u+lXacLGEEXMPYYLfxfcEynI53JojSPUWAho8CyVBgr6QTW5tqz/9YV6KO5zmWPAqx0wVhMhzA7C+bUdBhjEykq1+EYfBU+FAA/CkBgv+sIH5yEEiIAzxWg5UYnZv3pxN1CD37KvI+otzJhDKUAjHPD5zG2M8Pntf/yvvifj6XMnfX92mFvvQx8WTIL/2zIRlG+Czl7XfhjtAdftHFi/WN52FiDMaBUAZ6L9GBMUB4G+aajp3ULHSxbAB5GgF2oaX2GKuYWCsAmCsAbFIDVKGUuQZw5ny5gBqJY0SPNsQi3RiDEGkYBGPSIAPShAPRn5RcXMBi+jAk+jAO+5mgeJ8BHUdnNRbTabIRB+ygCv8AR8Tvt3Z+84NIJeIEiIPiHj8+RPGwgUcypkbSnEawU4WycYbTKYcxvoe95RYCNJmgZSUqFDxIRsDsF7ZEBmS4s2V6q+nDdMahHB7QQ2A7A8KLYCeg9BwPEDTyl3YAsPjJ1JKCoUAiMUFYUCoHetJRiYIayscouxhGzbWGIfJHg36LvHEzHIIiW24VTJPTtwpcx4iyH3JVX3/I7dpkXjBneW3pb3qO+vbfss0/InXs1YmXq7FLI/vumLKYpsZyvr9Aw41eyarDKSSUtyeelXoZs0a072EpTPEqvo5tghNECsd6eiktR0G6h4lYS8XNaZ7qCKqyI1faTOIdh1jpB8vxNC30NVjNWpVYelBl4CwfOMAb87MKnv3vwJWPATgrALgrAHrqA/X+78MM5N365KGsHCvHn9fs4nZSH1PQiTNmeCqsrrXTTe3QZ51mhWQQkppTdYotYPD9bLK9jDKu3vp+ACMBALQBmBG1/RFc+70x0ohB05vu68Pvoxu+mBz9nH37GAXRKQ+h6RjAS8dpVYTuoPg1mHbrEBov0ngGOFhTO1m9SiOi4umzVHYJm792wBkkUYBwayfg5gQ50yhlGAWb3WRIFbsNYlEQnQGKvzIaxKt/eDIQV25TFQKs9MFaIAFAY5uTAnEahGJ8E66kb8BlyDf79ryCgzxUEiQMYlIgSIzJRYXo+mq53YeyRAr035CX3fZTYnAY1ipFrvBNBjSjcym+nodT/OSc4wlKO452CJ+F4gxx8USITKQdz4Sm4j3ubXTg2tAifNXXhjcr5eLOKBwvj8zEt3I1RAfkY5JOOHiIADokAJ9HUOoyG5gHUNb9GLfU5qqmP6ALeQ0XpBzDXoLRajjj1El3ALESbzyJSjUeYKTMAn9LDf4GS/62+WgT8rT4UABGBYgEYSgGQKDCWovA0zz8LZZKkvmthBe2EFfIzrPDfSZC/CKn853QMEBGQkQEr6hQv9HESyY4DZgTtqswWlI5B3Sfw5gMRUN41A/qmH7Lk15/V21+mDLOS+IkA2E5A9giUkQCDld/w769hOwGKQECxGAzV/8eigFh6whAbk75XIZ0Fv3MrZAqsUH4WuYmp3MOADkEj7AUNFTaTf+dMWxgEkXP4+eZqqGg28Giei2Y2jZ7/ACafW9Fz/wUV8whi55Icgnk24rzH2Bc1VIyAP0vW2hejBCNSSYpJyUUaery9FL+rUsu1QJgUBFV2A90BI0mF92FV3EYREDdAUtIJWDWP2P0CDRjRmiTC0bwAZscMLPokAzuO5eCz3wrxOR3Al8cpAidd+JrVbO/f9hTjHxkDjly2pyTLLMEr6S5sOJQJnx5ZejdcVZ/xorr0A/CaSj8ARcmMXw4HP5cjVvYNHA+5q5AldxMK78VrzwgQ0e2hAPBoRHfhZ7ejgCkiIB2CMkOw3FMUNBYAPUV4ml4uLDsHmY3teQGOFuu1CzDbM4J15mfu8RVkWFDuNGwOpwsYIy6Abe9ZitQMuoBZN2DMYxRYmMqcnwFzWTbMlfmwXi6AtdIJi+RXS1n9F+VrAfCZLncQToHviDvwG3IdgQOIvtcQ2u8mogYmofSILDz2rAtNVrsx6FAeLhXQIRUVoc4XFICnc/l/XQhtRydmBR5Xyoz4L/nlX4Kv8rk+MnIFTjLn7yyXDte5IrizinCXqvRLP6pzQyferurCaxWdeCkmH8+GuDDKLw8DHXfRw7yBDuZZ7QCa0gE0pAOoq0QAtlMAZCjwPSSoN1FOvUIBWIF4tZAiMBcx5nTtAsJJ6BASO5gED5S+AKu/LQCELQCDKABD4EOBEBfgo0ZqEfBlHHD4kEyO6fxwy+DjvwU+dAMqhLkz7ASJfpIXnUIQIwJwniQ4Q6snfQLHSaKf2AAO6D4BFUonEEL1DmYFC6LNleHBYFbKoJf0HAF74ZCIwDMk/ngtAtaDxUNDdbUX21/sAGwhYPXw72dD7yIknYOsQIFsTMF0A8EUEn2vQiKYnyGEghDyDIxgwSSCjS10sobc2swIoziEs/qET+eRiCjGNA0zYgbxHBu4gI6CRyNqxr+goiiW0YIZ+mhGU2CixSI/hIp5wQtGFObnh89lSG227lmXHXj0Hv0l5sOIp1DEy8w7ioE4BFmaW4YVsfxbdAN0VrJajyJgVtlDgv6gO+tUPQqzDBU2Y77tkI/uM5Ox+3QWPqEAfPq7E5+fcGEHBWDXKQ++Oe3CfgrA97K68BKjgOwlcLMI5+4W4Ku/C+D7eDrM5hSB+jf10KUlHYHlP9ZRxaRzccTNpwA8+38IQM//EQAV1cl2AbGPawGQJcN6hqBMDio/Si8UMmShUE1+L3Upsg2X6DUCZvNX6ALoINvSjXb8CMaDOw3T+Qxl/BlxBOa44zAn0f1MvQDzebqA2cz08+gCJMYsugdzSQ6sZXQBSykES+kCWP2tBRSE2TnwnZ4F32fuwn9UEgKeuIngATcQ0pf2v/8txA6iADyViUqTnGi80o3BP3hwnLy9h/voepDfyzQKwNgChPek+/Ircd1U1v+5RVhTPxWQuSL+Y/xVjV923btAyn0UJd9H8qx8/Ni1AJ/Wycemqh6sK+PEixEFmBzkwgjfHAy0UtBDXUcHdQatreN6GFAmAtVTuykAX6C62obKpowEbKQArEMZ9TJjwGLEm/MYA2ROwBRE0AXIOoBgRRegHvYFPBSAgSS+OACKgBoGXzWcGAkHRcDHGkc8zcfPMhLMguWzCj6B20kw2q/Q3xkL/uRF/1vHAiv6LBuBPD7FBnGMInAYRvh3rLC7tQiokC22CASLCKwm+e2JQtInIKMDMlvQdgJsTP4P+wQ0uQNkRuB/RaCvVwTEEVAk5GYkEgmCKBqBT/J3CCgiwbSYwWxgFAUjZCwxzovxNkIn2AhjDg17Rh+LocKf0bDCJjIGEeECuooIRo3Iif+CETnFRgSFJYp5NoqiEjXt35BddTQm6332ZJcdK5rfbbQMpwkoOnIb7zgKSSxFogQji551R4cQXywCdFESD8rSUVWgs0r4WHcUmtX26Y5BVfdPqIYXWT1T4cNoWWlwJg5cyME2CsDHx1z4jOT/4g8XvvrLja/pAPZQAA78wyhwyYVfrtGR3mYMSHHh8HUPfLuykjbPgWrAo8xfqHwAZoVP7d8tEYYCYO8cTOGO9ApABAUgvNgBCPlJfAEFwIzurF2AFUcXEN8Llu4LkM7AETAT6N4YA6wadGm158CSiUGNlsNqugYWXYBq/ZZ2AarTJ7B0h+AePTlIPfkzzFG/wRxPFzCJ7XDaZYrADToBisCcZKj5d6FeyqQY0O4vJGEX5sOxkOL2IjErFwFTsxAw8R6CKABBQ28hbMBNhPW9gci+txDXPxGlh95DwoQCNFriwaC9RdibLtu/F2Hs8Sw4ZmczAhQgeNAlOCLrZVrKp+l/yS//egeYEZ7t5X/Emcpu/NklHfczC1F0mQ5gkgc/dnTikxr5eL9KIV6Jd+FF2v/JgW4KQBYFIAk91TV0VH+jtXmMAvALGioKgLmHAvClngtQ2ZSRgLdRXncEynyAxXo4sISaaQ8Jqol0AeMYBUZqFxDEzB+gBnn7APqR7ANI/EEavuoJQkTgKTgoGpYaS/JPIJ6GZZEMJhuvehGW77vwDd4Dn5BfGAtY8RkLzGiSP0o6BG0RMKJ+IyF+JoEOkmAyOvA5K6+IwFvaCRiBxSLAxh0wy3YCASSNP7Og39hHOgYlEpDMfk/YIuDL6i9biPt5nYDuFxjM/yt9AkQgBSDgEVAM5HZlhty3kO7AoBgIVMhoG3QItksYbyOUz8PYGHk0wyYQjBLh/4bywox4CBXxzAOYFAQzctL/wIqe+C+YxYji61EUBAqHiIKMr4uT0ItuYvndxFEESvB7YkSQSKD7Ccoyd8pW3hU+0iv2VOVv7LkE0hdQ/xyMJknwaZGPwK5p2HnKiW3HPdjK6v/Jn2589qcL2ykAO894sPu8B99e8OA7WX58tQA/3yrCSdmr4K4LwT1u69WBht4y7A/+jv16JMBgFNF9Fnq7MNsB2AIwUAuAogCo8K78Lkj8iI76aEZ21AJgxXijQBydQMne/CwUdLoAsyKvyWP8Lqs9q/cPFBdgNVgMq9FK7QJUC7qOtu/C6rgVZjd+XnEBA/bBHHIIjqfoAkYfox0/DWvyP1DTGFlm3IA5MxHm7BSoucz581ix59EJvEgBmJcPv7kFCHghD0Gs4kGTMhE8JgWhT95BxIBbiOpzE3H9biN+AAVgcAYqjstHwwVu9PvSgy1JbuR46NT/yYEfBcVvvBO+TybCt0RHDwWg93/JbyilxkWrCvip8lmcLV+AM08mw5PrhJNKnDSWX3pbXpBqTmyu7MHaEi7MDy/EpABxAJkYYCZSAK56BeB3rwB8TwewlwLwFSPAp6isRwLeQQXzdZRVa+kClqEkY0AJNQexsg+A9AWwiodbYxBqPqldgC0AA7QD8FX9SX4RgYG2EBS7AYqFg0JgUQhMk2RUIgJsrBYttEk763gZPgGfUwQOkhTMh1HiBk57BUA6Bf+gAFAcIugEwhgHQr4iaFmDpT9ARIBVLHAlsYQkFSfArC1TfANYUQIkDpCEfhIFZPKP9AmICxiihwiL1w2I/dfbjosA6I5BcQG2E9D7EQayYXndgC0CxY6g2BWIEIzRMOkOzBARAjnaz63Q8bAoClb4BA0zbLyG4nkl4iBCwKN+LMQXAdDCYD82I4vx9COPH4FssaW32ZKONIqAQIQgRlwBK6HegENEYKZXBF4kaUQE1sCUjsGyb+shRN0p+NjXjAHfawEwpdOuUTIczeSGFnfx8W8F2HLchY9Y+T8+5cYnJP/np9348ixF4LwbeygA+y97cOiqEz9SAH5NdOFcpgsRva/TAWRRAG4yXlBY5DbkWgA22m5EpgTHyt/K7yOKbSVyEL+n3toBqPBuDwRAkz+yAz9bR1sAYrraUcA7LGiIC5A9A2SRkF4pOMPuDKy3gFFgKVSTNTCa8/O2lr4Aft4udD3FLmAg299QFpoRv0GNoft5mrF0Mh3QNEaBGbfoBhgFZjLKzMqkGEjVzmXlz0PAzHwEPZ+P0Gl5CJuUjfAxaQgnN6MG3UFM35so0fc2Sva7g3KD05EwJh8N5rnR+yMnXrmZh1yXC69fy4X/KooJX/Mbk4Wg8sIfn3H/5b8IwLyKPnVwqtptXCldiGtz78Jd4ELBwQLcGEXb1ZIXo7obmyq5sSrOhTlhbkz0d2KkFoDbtgCYtgNopooFYB8FQIYCP0MVLQCbUNF8kwLwKgVgJQWAMYCV2u4MnI5IcxIFQFYC2n0BAV4XIPZfBMBXiRPoR9L3Z7UfQAwk+YcQIgJP8oMNh2XSEVgkAEVA6Q5CWlWTKu37BhxBu0mUo7TKQvgTrP50AJF/6n4CI/JXRoHDJA7VmlFAr+MPeZ9VmFUkiMoetBJ6yrCIQNBMyBZgVhAblT/JJE7ggQsYpjv87PUB9jBhsQDY/QAiAsVDhHb1FwFQgmARgGH8nfKYYhLMnxfCnxsiAjDCi2JXYAuCFoXQsRpW2Lh/QTuE8HH/ghU5QcOMGP8AsolmMcxInpPXCSWvyXvkeRSFNfoZ2xHQCSi5QafcmiuWkSBGRMAWAr077wMBkNEC6Q+gLS4nQ4UfkzxfsXpSaGv9DqMuHYCeLlwAn87p2HosFx+c8OBDVv6PSPyPT3vwyRm2u3NOfHneha8vurGXAvDddTd+vOnB4aQC/JXmRkQv2ulmmTDq3YBRo1gAJAJsgCF7BeoOTVsAzKgRJD8FIKxYAB7nZ2T2j+hgk98LiQLFLsAs0ZOfp58eEjTLP6lnBooLUFXpgLwuQFYKqsb8vM0YA1qxcLTn55W7Cj3+JRy99sDsTwEYcphR4CiMUSehxp6G8TQFcNIlqGdvwpxOFzA9FdZz6UQGfJ7Lht9zrPrP5SN4Rj7Cp+YhcmI2YsZkIPqpVMQMTkIs7X+J3rdRmiJQYVAqHhuZhwaz3Oj5rgvzLuZQAO5jR5oTIW/kQ43Ogf8zTvgnjCJXHPP+y38RgHW1/Frjes17uB5XgOTX78FVUIi8Xfm49iQdQHM3vqjuwaaKFIAYCkAIBcCvACN97lEA7qCHdgBn0MY8jubqKBoZhygA31IAvkYN3RH40YN+gApKYsBqxoDlFIAFFIA5jAHPMwZMRQSjQJgajRAlKwLFBQzWU4IfCkBf+Jq2CPhoERhEDNYi4EPn4KB4mJa4ATZek1lZTYbDYt61KAQOZjV/XpRAZsTQI7zoUv1PaRegItlwwpnRwn7UIqDCvtRzBGRkwBQRCF4HewmxrBuYT/DCB7ICBNIKB1Bs/EUE7E5BcQKyQlBPBhKSy7bjAiF7gDy2BUAF2ueE/EJ8LQDFCBnOIz9LKF1N6BhGk5FejPZi7AMoTXaSN7wY4zWUwEvgf5H5PwR/gEfIr1/3vkfIb0bbDqA4BvxLAGKnaQGQu/QYIgDx8+0RgtL8vsquhVGOWbz8Jh0D9O491b6FUZvRS/b6b3KLpHEiqFMGPv8zH5tPFeJ9En8Lbf9HxDZW/09J/u3/uLHjIkXgMkXgmkffYOVwSqG+xVpgZ1rpJvdg1GE1rX6cLmOfXhRkyNBk/HL+XfP4t0psEYHj9QkfQNfUkyLQnWLQlaD1D28HK6IdM3J7WwB0FOikXYCp5wX0gVGKMa7sE3rTEJXA777yZO0CVO05UPUYMxqtgPLeZly1fce+wWjX7bB60PX0ZSwZ+APMJ36BGs4CNJrtbtxZisAFGBOvwZxyG+ZUuqGpqUQafKfe07k/ZGouQonIybmIfSYHcWMyETc8DSWGJCOe9r9kr9so2+cOKg5KQ+URuaj3nBNdNxTihVM5yPbcx4/ZbkS/mw1Dqv90D3yr062Z1rr/g//mhx2D+iG1Rh6uxeUgb6cThflA7rZ8XB7kxuFmvAA1KADlC7EqigIQ7MYkCsAIhwhAInoY19DJPEcBOIEW6lc0UYfRQB1AHWM3auqOwK2MAe/TBbyl1wWUNddSAOgCzMXeOQGzEc0oEKmeRThtfKgxGsGs6oHGE951AdIh2JfHPv8SAe0CRAS8TsAyhxG0edZoLQKmOZHnp+pYoBwiBLNh+rxB+/4lif0TyX6SF/wUK+EfbAS0pWG/kkzMqOF7oGcLBn9sx4GgjdoJGOIEgkUEZAWhTBRiA5COQT86AdkgVFYD6tl/I/RcAX3jkYBh/4JeWCSPJfcHstIHkdiC4uzPKm+Q9ErILVlfW/lH4O0MNIo7A3Un4EQeBXaHoIqY6IXk/od41O7b5/gzIm2oqImPgM/lvLxHntP2S6egzv7RU2HEToHBqqr34o/1dgbqDsF5ekRAtuaSjTmMsvzOym3QAmBU3GZv3FH9OwoAHUD987oPQLXIRlzPZHzNvPo2yf/e3268f64QHxJbmP23kfyfsPp/TuygAHx9vQjf3inAoVTg5+vMtu3uwGycyp95kVX5iL0eQGYsyn0EZR5AzFzojUGi6JYiWCTC2W5Ce1AEupH8XbwC0JYCYMMR2Y7fiy0Etgt4GAPsDUSf1NODlV4fQAGUbcRlRKABf1cT6Qx8HRZjgGq3WXcGmt2+gtVzL0WAzmfQj1BD2caGs92NPkMnQBc0ng5m4g1YkxLhmJQMv0l3ETA5A6HM/BG0/Zr8k3IR/0wuSpLIJYeno+TgFJSi9S/bOwkV+iaj8uAMVB2ej3rTCtD59UJMP56D9ELgr7xClPmQ7mgcBYDiYNVazphsfWjK3t+P/PMxlblrSPgopNdw4p/4DLh/deN+LpBN9bg8gLmrsQtf1SjEpnIUgEgX5gZ6MNlXBCADA5T0AVynAJynAPyBluZvaKqKhwLtjsAa6mNUpQDI0uAE8w2UNxkDzFUUgKV6TkCcjAgwCkSpGRSBSQiTTUHUSARRBIKY9e21ATI3QCYH9fWKQF9W9+I4YIuARcdgmlRpc7i3T4Cqr2hdTYkEbMAWxcDByu1Ywmq8jZHgACvBL2wYrByMBSridxLI7hRUYSICMjLAyhX8HmQJsQpeS+Gg0gcvgj1HgCKg9xKguMhsQT1ZSMDGJrsNB8oswOFeyGOBTAiiSATx9WC+N5ik9sIIkd5+yewkYBj/5tBJ3mHASRoqjL8nbApB0QmfakMPAz46LOhFJM9HPvsvmFE29GP9nA04apqGFTWd4JEEFxS/14zm+6XDT3f6ySiBXe2F9JL79dCgTLaJ85Jf7uDL7G2UWaNnDhrl3rYnByVsh6qyR3cCGrJgqP5l5uZMONpmoPHEVOz6Jwtvsuq/w6q/6XwhNhMf/EM3wOy/7ZIHn9L+b7/iwY7rwJ7EXHyXfB+7/86Gb1tmZz0VmISqQgeXQJdRbpN3ezBGkRj+fSJikSRt+FCvALD6h5D8oZ34nEQPI/EjWlMMWnmFoJ0WAD0iIC6AMcDQcwIGwtRbh42w1wdUpSDqVYIyIrAYFmOA2exVugDGj9bvMgpsg9mFxebx3TB7fQvV7wcYg3+BMfQY1IjTMMecoxNgDJhwDY5nbsP3mST4P52CoKfTEPZ0BqImZCH6GQokq3/J8dkoPToLZUZkoMyQVJTpl4hyFIBKfVNRdVAmqj1FAXg2H51ec2PKkSwkuoErzkJU2iYCcI8OoAC+Dd6UCLCLAvDoZCAVaBrmoXFsVFlVPbgUlwzPBReKcoCcNXm40teJw41c2FW9CO+V8WB1lJsCUIjJPk6MMDMxSKWgJx1AZ+M82qnTFAB7JKCBKbsC2R2BNYzPUNWQCUGbUNGQdQHSGbgOpdVKxBuLCYkCc+kCGAWY3SOsSXQC47xDgzJDkC7A6gs/PTHIKwCEj2lDC4FFa2fxAlEwTDoBk07AVMx8agzB/CujBKZ0EM6wI4H5Aiyf1+ATsMMeMgz/1SsAR1hZfyLJmNvCvmYj+Yw5/CMKwSa7T4AiYE8ZlolCdhwwZBcg2QjEnxVZ9heU7cb19N8x/4IZxHN63J9HmQgUwr8nxJ4IpEJZVQkZ6y8e2xciy9i+GU6yRfDvjZipYRIq0oYZZUMmB5ky2Sdqjn6sImfbr+v3vWBDxvm9sMf9X+D/fV7D4nMrepZ97hEoQQz/T8wsWLLttp4LwJ8t8wGk4peQeQALCNr+kstYJV9mXl5tTxv2Vn+zIvN/wi5YVb9jxSQB6pyGklWCzbIQ0D4bEzalYuvfedjAir+Blv8tEv+dCyw4F4vwAYm/hZV/21UPPrnmxnbm/6+Sc7D/DrDu+wz4t8uEanALRk1m68oU7oqsunoEgGSMe4lV/Dk7xkRSdMMZu8L6avvvCBMB6MjH7bUAWGFtNBzaDbSnE6AwRDMKxHT2uoA+ekjQLMMIV57OTe8YRGchnYGyV4D3xqKWxAC6ANVKXMAWmJ0+0y7A7LkHZp/voPqzbQ3+DWrYH7BG/A2fURfhM/oKfMZeh9+4+DSY4QAAgABJREFUWwgcl4iQcamIGJuOKBI3ejxtPyt4/NgslB2Vg/LDs1DhiQxU6J+KCn2SKQApqDYwEzWGFqDBRBe6rCnEMz8yunuANBdQ48scGHQTQTNyENjqC3LA95BFzj+kv7LCLeVzfFbkS8iu5Mbl8iko4pfsyQaylufhcq8C/FjfjV3VCvFuaRdWR7oxL6gIU3xdGGVlYbCZil7GdXRRF9HePINWpswFkE1BfkA9c7+eEmz3A8h8ABkOfIcC8IbuDCytZG3AUgrAQgrAfArATArAdArAZESQsGHmWATLDEGSunhEwB4WLBaAPhoWRcDieZPvMR+IAJXafJLnRxISCcbZscDBxuBghXWwsjlmwXDQuvnTDQTRooUeZVWlAET8xKOIArNb+C7I8KAsITaK5wgEs7rIZiIyUShoDvE89JThoClaCOytwQTj/w3v7D8VLJWdvz+U1Vdm/oWxEYXTSkfIBB4SMWq2hkkiW1EkWQQra+RiPhcs0VDRgsV6WrCeGhwt895l6u9ifTRj2CCjScyYBd6OMOkNlyExxhcv5LE9848WNu5FWLJ4Jm4hwZ8ly2k1+FhXdv6cEl7E27MCDTlfin9H6eWsuCu9xBfb/yqxEUYFfl8VPyRZWP0r74FVgxW69nEY9S7CkM1E2uQjqsctfHIlHxv+uYc3zxfhdRafDaz6Gy8W4p3LLDoUgPevurHlugdbbzAK3AK+SvTg69u5mPJhBu12NjO4dACyqj5GgpWnAJS25wBI/jfFtURKPwcLQvhgVnm2l9DHdfU3Q1nlQ1ntQ1vzGrQiWmoRsCMBY0CUiEAn/hzpDOylOwP1hiGMAdIPoKrQWcgCoRoU0zr8XurTYjemS2y6HiYFwGhD59Oef0/nYhdwgCJwGObAX2EOOQFr6Cn4PHUOfiMuwX/kNQSMuoHgUbcRNjoZkaPTED0mg7n/nrb+pYjyI3NQ8aksJMi4/4C7SOiTgscYAaoPuIeaTxSg4dMUgJfdmPx9AaiZ+rbvDb/OhTEtGyGz8hHU4RtyIPA4HUD4owIQZym/M8tjX0U+BeBi9WQUprrhuXcfWYsoAN2d+LGeGzur8oKUcukI8FAAsukAUtHbuIGu5iW0VxQAdQLN1K9oZMrGoAdQ2/wGNZVsDiLDgR9SADZRADagrPEaBWAVSqnlXgF4iQIwhwLwAsk/g5hMAXgaIeYoCsAwCoA9ImAPC4oACPl7a1gaffjh+rGyUwTM4igwlK7gKb7GTE4h0LHAwQpMATAsEQAS1keGDF+Aw/8tOIJp06SDUMcAikDYITaG/Twyu4Z8TAHgBQ2msstswWDaXN0pSDLINuOy3FfvL0hCy8o/ufuQnvPPKhHM+BFMuxjCc3qKLytqGKtoGP+fXgxEksucfxLZjJbcuoyVawUbIBG9iuRd/QgoPrFrYMTZsBcDsdHFrYNV4tV/wYxnNSr5ihd8XykbxYuB7AVBa+z5/Rr8TKW8KC1YRaymned7S6+1j4QSe+99bJRl1i4n1f4N3eFnlH+LxH8XRoIQfyuJ/9D6K2Z/VY/ZvxFze0vZXiwf47Yk48OL+XjlshOvseq/etGF9bT8b14uxMYrhXiblX/TdTc2syi9f9ONrXcK8WWyE1+nF6DVC3dZaYk6F2BUk/z/LTP6VpiyDqDEUh1PLOm7iBztrf6Mi2G9SH6p/kJ+kjyUhA+1yW8LAB+H2yJgRra1XUCsdAb2hBXf194roCwFoMIYvU+AqsKYVI0xoBbFsx6vWyM6jya8Fi02QrXcDNV2K6yO2xkF6IAe/xY+vX6Eo+8RWAN+h2PQSfgO+Rv+wy4g6KkrCBl+HWFP3ULU8CTEjriLuBHM+yMzUHpUJsqOzETC8GxUejILjz2RiccGpqNyv7uoIgLQLwO1hxSgyQQXuq/0YOoBRnnXfeQU3UebvRTI57MQ/GIBgrrSIVkRZ+j44x4RAEcZHzPw8mtlNqOAAnClSTqKstwoSi1C1nwKQFcXfqxrC4A4ALsPoFALwGhHDoaY6eijbqOrukwBOIvW6iSaUwAaqx8ZAw7qfoCaxk4KwOeoYm5FJbUZFay3UF7mBFjezkC1BHFqIWLUi4g25yDSmokINRVhMipgjaMLGIEA9YS9MEiLAF2AkN/q5RWAXl4B6Eui9/e6ABGBIRQAwTCef5LnmcWtkaz6YwlePD1cKEcBra4PiRLEBhuynw3hMBvJTzwepADIJCFmS4qACpH+AF7cYOkUZBQIWcrHJG8Iq42+AelsOxYEP6ehihf5ECp0FhvhfMjKPyOcFdq76k9Ibsa+wupNIsWRRCX48zXeZuVhFY1nnpRlv4RZkseS7z2EXvr7HisTCeeFWXqLfm6V/oB4n9hM68rGWPb9/+ADEkaO/PmS1cu95T16UZ5VrPy7MCu8T1Jvtmf16ZV/ck569vm7K/J5Rf4cqfQVGZWks6/Sp6zGO0iOnVDV9tEmH4beH4DkV01uk7T34NMpD7WevoItV/NJfBfWXr6PV664KQRuvMasv/5qId4g3mTlf4vkf+e2B+/eduPdJDc+TnJiJ/1tRHf+rGbJkJWAsheBmcDIJp+rpIgj3UkMBVmPZjCzh9MVhvVj3KKdD+noJX9x9Rfyt+D1aa4fK3kuIkABMKPa674Ae05Ab37/Ayl+w/i9UFQq0U0+RoGpOgNWTV7/OnRgDRgDGq2F1ewNihyvV5uPYLZlDOiwA1aXvbC6fw+r509w9D4Knz7H4Nv/FPwHnkXwkEsIH3oNkU/cQMwTd1BiWArin7yLUk+loeyT6ajw1D2b/EOzUIUCUHXwPVTtn46qvZNRo28G6g5xoikFoNeKQszY58Tp/CLkFHrQeU8mjBfuIXhxPoJ7M35ZsZdNwyrzqANI8FchNz9M2IGCBA9utkvH/ZwiFN3yIGt2Nq50dONwHRe+rsILUKoAqyPoAAI9eNbPhTE+eXjCuoe+5h10M69QAM6hjfoTLdQxNFEyJbh4PsDXqKEFYBseYwyoaL5txwDzFQqAxIDlKKEWI9Z8CTHmPIrALEQY0xGuJiPcmkAXMBKBMiqgZFRgkF4n4FcsABaV2RR4XYBFlbYoAo6BNqxBWgyUdgTD+JzqTVegLHEEY/XkIWVN0jB9SFqfhbACPmIk2EcBOETLSNUM3U/Sfg1ZPWiGspEHkzAh0inISqg7BZfoPgEltx4Lnk/iMxaIEAhEFELZOEJpscMXMF6Q9JErYESS9FGs0HGva7LLGn8zng6j5FZW221sZJ+QzIweeuOPHRqGHGXjD735x059NMvuJHgs9xWs8jth8bx+XG4HHOW326jwOUFh0xt+EJUEX3khj/k7Kn1GkLgV+TsrsmIlEHq9/xd6Gq9R+UtCHlMIZTiveB+AKjtgVuHvq8zfLbfvfoxZt/I+e7y/OvNuDRK/5ilWxzOwmlyBRfL7dspFqQG38ebpfKw/m4+XrxZgzZUirKbVX0OsZdVfxxD76vVCvEbb/wbb4psk/8Y7jAZJRXg/KR8v7smG1eYerIZ3+PNPwKj6nf13y12C4l+2446+V6Bt/1UYiRtKGy/VP8Rr/UNI/hASPoTED2lG8BjagqATCG/NGMDXI9roGCD9AJaOAQN4Legmyo3k7xvH74xFpAqjXHVGttoLYNEFOBqs4Wd9nS6A17Q1xbjtp3C0/5JO4Bs4unwHx+M/wqfHEfj1+h0Bff5EYL+/ETzgHMIGXkTU4GuIHXIL8UMSUXpICsoOuYvyT6TR9megspB/SBaqEdUH80jiV+99F7X63EP9wU40H08BWObC9L1yN+lCZN/3oOfeDBizcxGyhBGgN+OXT+xNZZgP1wMoU1UNNsISv6q0F3kV3Ejtkak7AItu8AfMzMTVDoX4pZ4L31R14b34AqwNd+ElOoBpdADjKADDrEwKQBIF4Co6mOfRVp2mAJzQ/QCN6ALqm/tRx9xNAdiOqrof4ANUst5FBXMDypmvoYxag5J0ASXEBZiyWYgsEprFKPA8Is2pdAMyTXiMHhWQoUGZJSibhwbokQCJAT3hMHs8cAECRRFQFAENOgZF56D0CMGjfQPeiUOMBYY1hjFgAsWBNt2czi9pLkx/VlU6ATOMsSCMFlYWDYWzsYeSmHoPAVrdEFrNkNXaCRhByyGjA0q2A9dbgpPsIaz0YXQHYTwfxuoQsYwVn1Y7mrY5mjk19h02KP6sUiR8aRK0zC5W6j1wlN1P4h6AT8WDcBBWxR8IilECq1wl5uhKrKiPkVwJdCkJtJSEUYWRpRoVvtrPNqrycZVfiaN8TFT7DVb1n4mf/gVHjcPEj3x8yF6so3f1IaS3nudVjR/4Ov+OmoLv9NGnFv8WQW3+H0LV5XvrHib4e+vyd9Y5xvMkfd0/WRFPw2x4AY5GKayCWWz8+ag4/A7e+vse7X42VrHiL796HyuvFWEVSb/6usCN1ST+Glb+V264sI7W/9VbjAYUgDdSCrE1LQed590iwbIoLJfpMvj5HtvHqizfI51THK+FrGTUIxmMfBFDeR3608V1t6s/BcAKbcvrxUof3BxWcFM4Qgh5rMWgBV8XF9DqgQBYMV4B8K4QlPsJWhXHaBeg9wmoRgdZYz4/9xI46q6Go+F6mE15fVvQHbX5mGJFEe6wGz4d98On8yH4dvsZAT1+Q1DPPxDc6y+E9D2D8H7nET3wMkoMuI5SA2+h3IBElB+YgoRBaXhscAaqDc4m8bNRc3AOag3KQc1+Wajdi9W/TxYaD3Kh9Tg3+i0twJTdbvyZKesBPBjybQbU7HyE83wgf4/hF59oGGbVRwWgZogRnrK3yvfIKedE1uACFObcRxHtV9aMTFynAPzawI29Vd14v6QT6yLceCnAYwuAIxdPUgD6q2S9IKiTuoh26m+0Mk6imXnUFgCZD2DuQQ31JaqpTygAW1DJfI8C8BbKqfUUgFdQylyFeHM5BWARBWA+o8AcugDpEJxBEZiiOwTlzkHBxkgEGeIE6AKM/vDTk4N6UQAoAnJUdn+AKSKgIZFggBcP3YDdP1AsAiMoAKOIsd4oQDfgGM/nbEB+0unHqhfKisYYYIaz0oaxUsrQYAhzrrgAueVYMEktfQLBSzXMUMEyNjhW+zA2xghWpAjm9yjGhpj1MGI30uZLtZcOK6nY/Pnlv6el/pn4ldX3JBxVTsOqdoYN6yxB61ztH5LyAhsZ826NSzBqXrGP+jnP17xMUl55BJdI0AuwmI9Nwqp7EUb9S1ANLuvjQ/B8A3mNP7/+eb7vNBswf3fdUxpmvb8h+/uphudJ5HMwG/FvaXzhIZrI8SLPXyauETeIWzyfSnuexBycQsufDbN9LoJ7JKP74qvYdCUfy6/nYRkt/5KrRVhy/T6WkfgrBCT9CpJ/5S03XmblX0XirybW3HZibSJFIDUf719hnu14G476qTBq/UUCfg8j4SsYZSUWUVxjF8KMmQU9azGClTp8MAWA7SGkm03+kPZEG5voQc0oAI1J/sZaBCw6ARXczHYCXgEw9cxAWSAk/QD9dD+AKvMU5K7CZgIjBmOAqkL3WI2Fo+Yifucr+LfR3TXeyCiwmUL1ERytP4VP253wab8Xfh0Owr/zYQR2O4Lgx48jrPsphPc8jcheZxHX5yLi+15F6b43UK7vHVTsl4xK/WWoL8Mm/6Bs1Cb56wr6Eb0z0bBvDpoMdqPteA/6L3Zi8k4X/rxXiJz7boz8LhPmzFwtAMG9eP38y6UYhvXwJiFKqToUgLsHKh9GTtkCZA7LgyfvPgq1AOTgVuci/N7IjX1V3PigFNU43CsADifGW7kYTgGQkYDe5i10MRgDjDNobfyB5uZvaKx+QgN1EHUYA2rKFmHeGFBJYoB6lwLwJgXgNZSiC4inC4ijC4hVCygAEgNm2y5A2VEg1HiaLmAsXcAouoChFIBB8DcGUgT60Amw+hs9H8BUBIXAIJTuGBQnUCwEthgoVewGeCEdjAMOugHHWD2VWOnZg8/CcNDaBayHTxBtbehukp+WWRYMhTLnhmwmmJlDmdvlVmAhJHcw3UAIxSCU9l62AheEr6Xd53uiN+iKL8Q3SHxV9ms2WEaLCr/QNtMmVyHRqgmRr7GK3mYVvUMks7qmwazPY4NEEjAJeituVlOrcSptJtGUlZWQffytVoI0DVM6x3g0WnvRNp1ViO9tnfQAqlWiPlptkuBolwyrLc+1JnHb3IXJKGi2y6B95c9rw5/Hc6pNKp97X2vP1zry2CkdqtM9IovIhtGemVPuIaDvHcCq0yWPxL+G1i8l4tVjWdh0KweLafGXsX0tYsVfSJu/6IbAg8Uk/WJm/SWCO26N5bddWJlIQUh0YmWSC28mscqtTdVRwlGXQlPzVxJwD6v/x6z+b+o9AJTMS5D5Cjr/S+8/CRvWi9eoMys7rX9wa5KdNj+IFT+IpA9sxGNDCkETikITWwDECXgFwJ4Z2M3uCCzRF1ZJFpPS/LnlKAAVxtORUWgqP8drOAdmjUUway2jeDIG1H+DzuddOJp+AN+Wn8CvzQ74td0D/3YHENDhBwR3+hlhXX5HRNeTiHr8L8R2P4v4Hv+gTI8rKNfrOir0uoWKvRNRpW8KqjPv1xiQhVpEnQHZqD8gB/X75aJBb1Z/CkDzQR60G+vGgAVOTP26EH9keJBHBzCWDsBnRj7CKAyBPc6KANxVylHnUQGoG2ZEpv1Iq5hblg5gRL7eCbiQypw9PQdJXe/jRGM3vqUAbCnlxmvhHixgBJju48LTVp4eCnzCTLP7ARRjgDqLtob0A/yOJjIhSP2AuowBNdXXFIAvKACfUAA+pABsogBsRBljPQXgFcaA1Yi3ltMBiAt4CTHWXERbsygAzxHT9KhAqB4VGKOXDcssQX8RAboAP6s3fLQD4AVSjAMiABq2CBjaDRQLQT8Yikf1cLjw0Q5CmUosnYTKIQuLnqYTmA5HwGtsFGL/6QDCmYUf3HPwXWKDLQKhfI/cCix0nQ3ZAjz8VU1+I5pxIXYzzBJbafm/ZE7dC1We9rrS78zPZ1g1WD1JeqthKnwap8C/2Q3EdLxBy5eMek/dQeORSWg2NgXNJ6Si2YS7+tjy6RS0mkhMSUFLovWzKWgz1YtpKWg7g8cXktF6ZjJazuT7ZvHc7BT9vNULSQTPPy+PCZ5rM5uYw/Nz+J55qYQci8Hn8++i5Vz+Xv06MT8VLXhsTsixFd/Tiu9pwfe0fjENnVekYuhb9zDv22xsvVaAj5JydNZ/iYRfeCMbS2jtF990adIvIhaQ9AuLQeIvvOPSWEziLyXplyY7sSQxH6+cpaB0TYajcSKF8rS+QahK4DWRPQ5LruV3zPgV/TwMWe4cPpZCPFT3/puhPQhW8pC2rPatCFb4QJI/qDEFgOQPagCTIqDoBAxCi0B4S68AdKB760ph4c/QdxJiESk1jNeR7aX8OEaBiRSBGRSB2YxSC2HVpAOszSJQbz0j0NsU683wab4Vfi2/gF/r3Qhosw9BbQ8ipP2PCO94FFGdjiOmy58o0fVvlOx2DuW6XUKFx6+iYvebSOhxG1V6UwD63KXlv4da/TJRh9a/Qb9sNCDxG/XJRrN+eWg1uBAdxnow6CUnpn9dhFP3ilBABzBmVxp8pzgRtogC8PgZftYKaUpZdR8IgOmw6oYb0Wm/VjkBpwjA6FwU5hdpB5D3ggvJ3Tw40bAQ+6t4sJUO4PVIXpRAF57zdeIZCsBIMxtDzAz0sZLQlQLQ3jyLNhSAlhSAZsZPjAHfo+6DdQE7UMWQ4cCtSDDeRznjLZRVr6OMKXMC1tIFvIwSahmdwCIKwHx7RECJC5AoINOEnyH5RQBGMAYMpQgMpgjIvoF9tAD4iACIC5CjyYsl4GPDFFAIrD42KAiGEkGw+wdsJyAjBcUiMBoOxwRYPhOJZ6F8XqATkE6/7azwOykAzJphW+gEWM0pAkbY23y+gY2NQhD2Oqs+EfUmwTwaswlGHCND/HZYZXbbVj+BObky1ZhW3ad+JvyaZSCu6y0MIqne+Codxy7m4WbGfaTmeZDmvI+M/EJkEvf0/f7uI70YziKkuwvtewrKDUGJNGchUuWuwHycwvcnFRQikcc7/P+38ty4kefCNeIqH1/KdeNCrgvnibPEmVwnTvN4iuf/yHHheI4Tv2XbOJpVgF+ynPiJx8PEocwCHOTxW772LY/7MvPxzb1c7MrIxY70bHySkoNNd3Kx/lYeXpEqfpsVnZZ+IfO8YAEfL7gtRPfgJeLFRB6JBfI80X7+YhKfp7C9JRdhQWoB1iU50WouhZLRwqx3TXcwGqz+qjy/39Kv251/srORVH+ZCh1O+x/G6h/KWCj2P5iVPIiZPpDWP7AJ8ZD8VlB9DS0CQV4XEMb3SQTQAtAZ9u7BjJklKCil2GbKjIRVfiwcFZ+BVWk6zMqzYFWdD5MiYNZcziiwDj4NN9IFvA/fJtso7F8goMVuBLXah5A2BxDW9hAi2v2MmPa/U/BPIr7zKZTqfBZlulxC+a5XUenxG6jc/Taq90hFzV7pqNU7A7V730N9Zv4mtP9N++YRrP798tFmcBE6UwCGLnRhHh3AX5l0AB43Rn2eAWtCLoKWyjAgI15A+f8RgDoRRvTdo9VOwlnBjeyxeSiiA5BOwLxZbqQ87safjTw4QAH4uLQbGygAS4PdmOnnxkRHPkZbORgqIwGOZHSzrumOwDbGXxQAWRgkHYGHUM8sng+wE1XVdgoAXYD6EOXVO3QAr5P8tgCU1H0BK3QUiKELiDbnevsCRARksdAkugAZFRhNAZDNQ2RUQBYMSV+ARIHeui/gXwJAKC0APWnrRQRsR2AYfSkC3r4Bb7+A7QRGaBfgoAuwJw1Jn8AUPWnICnyDDYP2PexzQkSADU9u/hm+iY3tbTYYkl5uAxZJQYgm8WP4WtzHJL/04u9jQ/2ZxGe+rnqJ9jWZtjANCf2T8Py7t3GVxHM63YxfbuTmu5BHEuZkFyI7hwKQ5UE6kcbnqTwmZ7qRpOFCEkmZmO1CIi/4HeJmlhvXef7aPZL8Hkme4cKFdCcupLnwd7oHfxF/pBfieJoHx+4W4Tfi6N1C/JJWiMM89wMff3/Xg/3EvlQPvkl1YzfPfZXixpd8/gXxKV/bxvMfEpvvuvE28SbPrU914ZUUJ1YnF2BFcj5W8riK1XsVK/oyVvNFUtkfVPlCLEgs1CSfX4xEgRvzeJzH53OT+Ty5EHP5Ny5LysasA1nwbX0Hcq8BR71T0BuOykiGTP0tJUN/ModCZkZO5nWRRVIU9VC6vRC2g2ASOIjZP5D2P7DZQ/JrAbDJbwtAA+0C7H4AiQHiAtpBNgzRMUDuISA3EIl/AlZptpWyoykCjBoVp/JveYEuYC6v7wK6AApA7Vf4d74Jnwab4dvwI/g3/hyBTXciqMUehLbcj/DWPyCy9U+IafMrSrQ7gVLt/0TZjmdQoeNFJHS6gse6XkfVbhSAbsmo0f0uavVIR71ezPy9WfVJ/hb9CtC8Tw5a9MlDm4GF6EoBGLGEMeqbIpzJKkK+x4MnPmAsJKdDljkR3JEC4F+REcB6GAEoADXDjZiUIzXoABIoAONsAbh/swh5c1xIfdxFAXDh+6pufFrGjY2RTiwPdmG2nwuTHXkYY+ZgmJmJflYyupvXKQAX0VY6Ah/MB/iJAnAQtWU40JQYsIMC8CkqGR+hgvkeyplv0QGIC1hnxwAZETCXUgAWIlrNR5SaTfLLQqEZem5AqDkJIWocBaC4Q5BRQMmSYZkbYDsBHQW85LdU93+JgI1eJL+4gP7/EgFlPYwDFp2A8oqA8mEcoCNQPnOYE2n5Qz6DfevxrToKGGHveUXgHTYUPpa9/WO20vZ/xsxPx1CaDbXcEVrFU7BqXIFqkoTQ1pkYvTwFV0ioArcLLqcT2azc9ygC2dlupGcW4S6RQqKnkMjJGST8PZI83Y3bJPFtkvUWH9/Q8OBqehGuEJcyCvEP898/PJ7n+bN8398k6F/8PafSKOZ8foLPj5Gwv6UW4ijxC/ETnx/i+e/5vgOsut/yuIfH3Ty/kwLwBcn+OfGpINmNbczjW3j8gMKwice3SNg3Sdz1JPmrxGoSfBUJvoIEXkoiL+L7F1IMFkhVTyrES4SQXhOdmJNsYzbfo48pPJ9ahDn8fbPvZmHd5TzED7gBnyYpUHXOMWsfZPbfTlGVYdP1euGPzHbUaxsiGOHChpP8FPYH1b8DyU37H9gSPrT+Dsn9D8hfz4u6fE99kr8Rr3ET/l8KBQVArw2QjsDorrBi2K5iGSlL0FmUZFspPQpWuQkwK0xlDKBTfIwCUGUBfGosh08tCkCdN+Bb913419+CgIafIKjxDoQ0+wZhLb5FRMvvEd3qJ8S2OopSrY6hbOuTqND2NBLa/YPH2l9C5U7XUL3zTdTqkoQ63e6ibrc0NOh+D016ZZP4eWjZl46odz5a9cpH+wEe9Bjrxtilbqz4htc+kwW8sBADNqbCGl2A8BUFCGvDuOlbIYUC8LATkAJQlQKQ+EvN43BW9iBrDAUgV4YBi5A7twDpvdz4u2khDlVzYXtZD96JcuHlEKo0BeBZCsBYCsCTFID+FIAe1g10sq6gnTqH1uYpPR+gsfkL6ps/oA5dQC31DQVgF6qY2ykA21DR/ADlxAWoN3QMKGmKC2AMMJcj1lpMAVhAAZiLSGOmNwo8h3BGgVCJAjJNWEeBYXrJsN434P8UgMd1v4DtBnp6haDXgxig+wO8U4iV9YQWAZkrYMpcAccomD7joXx5gf2e4Zc3GcpvEXMk82aoCMDH2gWo8A8Inosgovg8mi4h9gtWpN0wSpL8ZY/CSDitye/bMA2x7VKx6bss3HMVeG/3nY9c2n1d7aXK37uPOyT7bSKRRL7D6n2b5L1F3CAhr5OcV0m8KyTJ5ZRCoggXee4CyXKeJD57l3aex79ThfgkPd/7h4YTJ4ljKQX4jTia7MIRkvfnZFle68IPfO0gs/b+pALs5XEPsYvYyfMy+2473/cZH3/I//se8Q5t+cbUfLzOx6+x2r/C/7cmSaq+E2tYyVdREEQAlhAL+Hte4v9/kcf5/Ft0ZS8mPT/HLC9mEi8I+Hme52edyfevpZuoNfEGq38yrPoXoWr+BtldyJKdhkrLuv+X7X0IZF1ExCRWbUa5sCdIfJn4wwIQ3IXEJokDmf1Jfp8AIX+x7beJXwwzuB4FoKEWAFsEmus5AWZEB1hRXeCI7g5L30qM7aUkC0YpuoAy4xjtGBUTnodFAfChAPhVpwDUXAuf2q/Dt/bb8K/7PgLrb0NQw+0IbfI1wpvuQ2Sz7xDT/DDiWh5F6ZZeAWhzGpXanEfldpdQrf0V1Oh4A7U7JqJulxQ07HIPjbtloVmPXFb9ArTu60Hb3i606ZGPznQAvcd58PRSD1bvKcRFusEcRsPHV9MxjcpHqAhA8xMsaGUSKQCPDANaZkKYEXnz51q/w1mNtnOoPQpw/xYFYH4+7vVx41xzDw7X9GBHOQ/ei3ZhdQjzmYwE+BRgvJlLAciiAKSil3ULXUzZHuwC2ph/UQCOo4l5BA3MQ6hrfkcB2IsadAFVzS/xGGNAgskYYL6LsmoDRWA9SpnSGbhKC0CctRSxdAFRah4FYBarv0wRfp4CMI0CMJHkn0DYUcDfGOKdJdiPAiAdgjIs6MW/XEAxvH0CIgLe2YN6dEBmEFpDCAqBYxgMxwhW/TEERcCPDcuPudKPKh+4hg3lIzYOxgC563C4iADdQAQRZZNfkfxmqQO0p0dYHc7DrMIL0TgNZbtfxb7j2cgu9MDJbJ5Py5/NTJ6ZyyxP25aaQUtPy34rLd+u9Kn3cTNFbpHtxjWS4hLJcYmkuJRk4wJJ9g+r6Tk+PkuC/U2i/kWcIv4k/iAZTyYLXPidx9+8pP+FxPuJlfcwH/9AHKQAHODr+/j6Hlbr3cQunv+K2MHfuT25uPK7sZWvfcjj5mSZmefCRuIN4rVERgBiNR8vZxxYliLw0AEUYiFJ/yKfz6OAzOVnkco+h59rNt2HJn6qwIXn05wkfyGeJ6bx8cuJBWizQMb8b0NuBGqwnaqqFNWKX9B+y+zItXRai/idy9oJVmHZE4HW3wzhtQxmXg9m9Q/qSPtPEgewogfQ+gfQ6geQ7IGCOg9gBfFIQVDSIRjS+IEAmBQAvWlIlKwOlH6AXhQAFg0KgFnSFgCr3BQKEgUgYTYclV6Cb5Xl8K22Bn41Xod/rbcRWGczQigAYQ2+QHijnYhovAdRTQ4gtukhxDc7gtItfke5VidQodVfqNT6HKq0uYhq7SgA7a+jVvvbqNcxGY07p6NZ1yy07J6H1qz67fq40IFo36sAXQcVov94uvLlLry6x42rbEu5bjfaLUmCGpmNiAXZCG92jG27xE2l/j0RqEyICrt8qOZR5Fd3IbtnLjxsjPcT7yN/cQFyBjBDtmKVqO3BV+U92BzDixxKRQ8swvO+LkxQeXjKzMYARxp6m7fRTV1HZ3UJbfSEIBGAo2igDlMA7BhQw9yNasobA8wtOgaUV9IZ+AZKq3UUAcYAtRJx5jLEqkWINl/SLiBCzSL5RQCmI8ycYouAMRZBjAKB5jB9";
    private static final String B64_C = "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";
    private static final String B64_D = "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";
    static final String BRAND_LOGO_B64 = String.join("", B64_A, B64_B, B64_C, B64_D);

    private static volatile BufferedImage baseImg;
    private static final java.util.concurrent.ConcurrentHashMap<Integer, BufferedImage> cache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private BrandLogo() {}

    static BufferedImage getBase() {
        BufferedImage img = baseImg;
        if (img != null) return img;
        synchronized (BrandLogo.class) {
            if (baseImg == null) {
                try {
                    byte[] raw = Base64.getDecoder().decode(BRAND_LOGO_B64);
                    BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(raw));
                    baseImg = decoded != null ? decoded : new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
                } catch (Throwable t) {
                    baseImg = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
                }
            }
            return baseImg;
        }
    }

    /** Progressive multi-step halving (mipmap) downscale for razor-sharp HiDPI rendering. */
    static BufferedImage scaleSharp(BufferedImage src, int targetSize) {
        int s = Math.max(8, targetSize);
        if (src == null) return new BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB);
        int w = src.getWidth(), h = src.getHeight();
        BufferedImage cur = src;
        while (w > s || h > s) {
            int nw = Math.max(s, w / 2);
            int nh = Math.max(s, h / 2);
            BufferedImage tmp = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2 = tmp.createGraphics();
            try {
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.drawImage(cur, 0, 0, nw, nh, null);
            } finally {
                g2.dispose();
            }
            cur = tmp;
            w = nw;
            h = nh;
        }
        if (w < s || h < s) {
            BufferedImage up = new BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2 = up.createGraphics();
            try {
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.drawImage(cur, 0, 0, s, s, null);
            } finally {
                g2.dispose();
            }
            cur = up;
        }
        return cur;
    }

    /** Smooth anti-aliased circular mask via AlphaComposite.SrcIn (never setClip(Ellipse2D)). */
    static BufferedImage maskCircle(BufferedImage src) {
        int w = src.getWidth(), h = src.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = out.createGraphics();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(Color.WHITE);
            g2.fill(new Ellipse2D.Double(0, 0, w, h));
            g2.setComposite(AlphaComposite.SrcIn);
            g2.drawImage(src, 0, 0, null);
        } finally {
            g2.dispose();
        }
        return out;
    }

    static BufferedImage getScaled(int size) {
        int s = Math.max(8, size);
        return cache.computeIfAbsent(s, sz -> scaleSharp(getBase(), sz));
    }

    /** Draws a 2x oversampled sharp logo into logicalSize x logicalSize with bicubic filtering. */
    static void drawSharp(Graphics2D g2, int x, int y, int logicalSize) {
        Object oldInterp = g2.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
        Object oldAa = g2.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        Object oldRend = g2.getRenderingHint(RenderingHints.KEY_RENDERING);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.drawImage(getScaled(logicalSize * 2), x, y, logicalSize, logicalSize, null);
        if (oldInterp != null) g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, oldInterp);
        if (oldAa != null) g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, oldAa);
        if (oldRend != null) g2.setRenderingHint(RenderingHints.KEY_RENDERING, oldRend);
    }

    static ImageIcon getIcon(int logicalSize) {
        return new ImageIcon(new java.awt.image.BaseMultiResolutionImage(
                getScaled(logicalSize), getScaled(logicalSize * 2)));
    }

    static List<Image> getWindowIcons() {
        int[] sizes = {16, 20, 24, 32, 48, 64, 128, 256};
        List<Image> icons = new ArrayList<>(sizes.length);
        for (int sz : sizes) icons.add(getScaled(sz));
        return icons;
    }
}

/* =============================================================== */
/*  LOADING WINDOW -- floating obsidian liquid-glass boot splash   */
/* =============================================================== */

@SuppressWarnings("serial")
class LoadingWindow extends JWindow {

    private static final int W = 460;
    private static final int H = 440;

    private final int             durationMs;
    private final SplashPanel     splash;
    private final long            t0 = System.nanoTime();
    private javax.swing.Timer     anim;
    private final List<String>    stages = new ArrayList<>();

    LoadingWindow(int durationMs) {
        super();
        this.durationMs = Math.max(1500, durationMs);
        stages.add("Initializing obsidian UI & graphics");

        try { setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) {}
        try { setIconImages(BrandLogo.getWindowIcons()); } catch (Throwable ignored) {}
        setAlwaysOnTop(true);

        splash = new SplashPanel();
        setContentPane(splash);

        setSize(W, H);
        setLocationRelativeTo(null);
    }

    /** Start the 60 FPS paint loop (call once, on the EDT). */
    void start() {
        if (anim != null) return;
        anim = new javax.swing.Timer(16, e -> splash.repaint());
        anim.setCoalesce(true);
        anim.start();
    }

    void stopAnim() {
        if (anim != null) { anim.stop(); anim = null; }
    }

    /** Appends a real boot telemetry stage (thread-safe). */
    void pushStage(String label) {
        if (label == null || label.trim().isEmpty()) return;
        String clean = label.trim();
        synchronized (stages) {
            if (!stages.isEmpty() && stages.get(stages.size() - 1).equals(clean)) return;
            stages.add(clean);
        }
        SwingUtilities.invokeLater(splash::repaint);
    }

    private float elapsedMs() {
        return (System.nanoTime() - t0) / 1_000_000f;
    }

    /* ------------------------------------------------------------ */

    private final class SplashPanel extends JPanel {

        SplashPanel() {
            setOpaque(false);
            setDoubleBuffered(true);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                                    RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL,
                                    RenderingHints.VALUE_STROKE_PURE);
                g2.setRenderingHint(RenderingHints.KEY_RENDERING,
                                    RenderingHints.VALUE_RENDER_QUALITY);

                int w = getWidth(), h = getHeight();
                if (w <= 0 || h <= 0) return;

                float ms = elapsedMs();
                float t  = Math.min(1f, ms / durationMs);   // 0..1 timeline
                float in = Math.min(1f, ms / 450f);         // content fade-in

                RoundRectangle2D shell = new RoundRectangle2D.Float(1f, 1f, w - 2f, h - 2f, 24f, 24f);
                Shape prevClip = g2.getClip();
                g2.setClip(shell);
                paintBackdrop(g2, w, h, ms);

                Composite base = g2.getComposite();
                if (in < 1f) {
                    g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, in));
                }

                paintHeroOrb(g2, w / 2f, 94f, 54f, ms);
                paintWordmark(g2, w);
                String activeStage = paintTelemetry(g2, w, ms);
                paintProgress(g2, w, t, activeStage);

                g2.setComposite(base);
                // Soft top specular highlight inside rounded card
                g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 22),
                        0, 64, new Color(255, 255, 255, 0)));
                g2.fillRect(0, 0, w, 64);
                g2.setClip(prevClip);

                // Subtle 1px glass border
                g2.setColor(new Color(255, 255, 255, 31));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(shell);
            } finally {
                g2.dispose();
            }
        }

        /* ---- deep obsidian liquid-glass backdrop ---- */
        private void paintBackdrop(Graphics2D g2, int w, int h, float ms) {
            g2.setPaint(new RadialGradientPaint(
                    new Point2D.Float(w * 0.5f, h * 0.38f), Math.max(w, h) * 0.72f,
                    new float[]{0f, 0.58f, 1f},
                    new Color[]{new Color(0x0A0818), new Color(0x060510), new Color(0x04030A)}));
            g2.fillRect(0, 0, w, h);

            float drift = (float) Math.sin(ms * 0.00055) * 20f;
            float cx = w / 2f + drift;
            g2.setPaint(new RadialGradientPaint(
                    new Point2D.Float(cx, 96f), 205f,
                    new float[]{0f, 0.55f, 1f},
                    new Color[]{Theme.alpha(new Color(0x38BDF8), 0.14),
                                Theme.alpha(new Color(0xA855F7), 0.06),
                                new Color(0, 0, 0, 0)}));
            g2.fill(new Ellipse2D.Float(cx - 205f, 96f - 205f, 410f, 410f));

            float drift2 = (float) Math.cos(ms * 0.00042) * 22f;
            g2.setPaint(new RadialGradientPaint(
                    new Point2D.Float(w * 0.82f + drift2, h * 0.86f), 190f,
                    new float[]{0f, 0.6f, 1f},
                    new Color[]{Theme.alpha(new Color(0xEC4899), 0.09),
                                Theme.alpha(new Color(0x6366F1), 0.04),
                                new Color(0, 0, 0, 0)}));
            g2.fill(new Ellipse2D.Float(w * 0.82f + drift2 - 190f, h * 0.86f - 190f, 380f, 380f));
        }

        /* ---- BrandLogo 108x108 hero + breathing glow + 2 rotating orbital arcs ---- */
        private void paintHeroOrb(Graphics2D g2, float cx, float cy, float r, float ms) {
            float breath = 0.85f + 0.15f * (float) Math.sin(ms * 0.0026f);
            float glowR = (r + 30f) * breath;
            g2.setPaint(new RadialGradientPaint(
                    new Point2D.Float(cx, cy), glowR,
                    new float[]{0f, 0.55f, 1f},
                    new Color[]{Theme.alpha(new Color(0x38BDF8), 0.24 * breath),
                                Theme.alpha(new Color(0xA855F7), 0.11 * breath),
                                new Color(0, 0, 0, 0)}));
            g2.fill(new Ellipse2D.Float(cx - glowR, cy - glowR, glowR * 2f, glowR * 2f));

            // 2 smooth-rotating orbital light arcs around the 108x108 orb
            AffineTransform old = g2.getTransform();
            float r1 = r + 10f;
            g2.setStroke(new BasicStroke(2.0f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.setPaint(new LinearGradientPaint(
                    cx - r1, cy - r1, cx + r1, cy + r1,
                    new float[]{0f, 0.5f, 1f},
                    new Color[]{Theme.alpha(new Color(0x38BDF8), 0f),
                                Theme.alpha(new Color(0x38BDF8), 0.90f),
                                Theme.alpha(new Color(0xA855F7), 0.15f)}));
            g2.rotate(Math.toRadians(ms * 0.055f), cx, cy);
            g2.draw(new Arc2D.Float(cx - r1, cy - r1, r1 * 2f, r1 * 2f, 20f, 225f, Arc2D.OPEN));
            g2.setTransform(old);

            float r2 = r + 16f;
            g2.setStroke(new BasicStroke(1.25f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.setPaint(new LinearGradientPaint(
                    cx - r2, cy - r2, cx + r2, cy + r2,
                    new float[]{0f, 0.5f, 1f},
                    new Color[]{Theme.alpha(new Color(0xEC4899), 0.05f),
                                Theme.alpha(new Color(0xA855F7), 0.72f),
                                Theme.alpha(new Color(0x38BDF8), 0f)}));
            g2.rotate(Math.toRadians(-ms * 0.038f), cx, cy);
            g2.draw(new Arc2D.Float(cx - r2, cy - r2, r2 * 2f, r2 * 2f, 150f, 195f, Arc2D.OPEN));
            g2.setTransform(old);

            // Subtle orbiting spark dot
            double ang = ms * 0.0014;
            float px = cx + (float) Math.cos(ang) * r2;
            float py = cy + (float) Math.sin(ang) * r2;
            g2.setColor(new Color(0xBAE6FD));
            g2.fill(new Ellipse2D.Float(px - 2f, py - 2f, 4f, 4f));

            // 108x108 circular BrandLogo (2x oversampled for HiDPI sharpness)
            BrandLogo.drawSharp(g2, Math.round(cx - 54f), Math.round(cy - 54f), 108);
        }

        /* ---- PROTON wordmark + AI WORKSTATION · WINDOWS pill ---- */
        private void paintWordmark(Graphics2D g2, int w) {
            String word = "PROTON";
            float sp = 7.0f;
            Font f = Fnt.get(Font.BOLD, 25f);
            g2.setFont(f);
            FontMetrics fm = g2.getFontMetrics();

            float total = 0f;
            for (int i = 0; i < word.length(); i++) {
                total += fm.charWidth(word.charAt(i));
                if (i < word.length() - 1) total += sp;
            }
            float x = (w - total) / 2f;
            float baseY = 198f;
            g2.setPaint(new LinearGradientPaint(
                    x, baseY, x + total, baseY,
                    new float[]{0f, 0.52f, 1f},
                    new Color[]{new Color(0xF8FAFC), new Color(0x38BDF8), new Color(0xA855F7)}));
            for (int i = 0; i < word.length(); i++) {
                g2.drawString(String.valueOf(word.charAt(i)), x, baseY);
                x += fm.charWidth(word.charAt(i)) + sp;
            }

            String sub = "AI WORKSTATION \u00B7 WINDOWS";
            g2.setFont(Fnt.get(Font.BOLD, 9f));
            FontMetrics sfm = g2.getFontMetrics();
            float stw = 0f;
            float ssp = 1.8f;
            for (int i = 0; i < sub.length(); i++) {
                stw += sfm.charWidth(sub.charAt(i));
                if (i < sub.length() - 1) stw += ssp;
            }
            float pw = stw + 24f, ph = 20f;
            float px = (w - pw) / 2f, py = 211f;
            RoundRectangle2D pill = new RoundRectangle2D.Float(px, py, pw, ph, ph, ph);
            g2.setColor(new Color(255, 255, 255, 11));
            g2.fill(pill);
            g2.setColor(new Color(255, 255, 255, 24));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(pill);

            g2.setColor(new Color(0xA5B4CF));
            float sx = (w - stw) / 2f;
            float sy = py + (ph + sfm.getAscent() - sfm.getDescent()) / 2f;
            for (int i = 0; i < sub.length(); i++) {
                g2.drawString(String.valueOf(sub.charAt(i)), sx, sy);
                sx += sfm.charWidth(sub.charAt(i)) + ssp;
            }
        }

        /* ---- live boot telemetry card (last 3 real startup stages) ---- */
        private String paintTelemetry(Graphics2D g2, int w, float ms) {
            float x = 36f, y = 248f, cw = w - 72f, ch = 98f;
            RoundRectangle2D card = new RoundRectangle2D.Float(x, y, cw, ch, 12f, 12f);
            g2.setColor(new Color(255, 255, 255, 9));
            g2.fill(card);
            g2.setColor(new Color(255, 255, 255, 22));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(card);

            List<String> snap;
            synchronized (stages) {
                snap = new ArrayList<>(stages);
            }
            int n = snap.size();
            int start = Math.max(0, n - 3);
            String active = n > 0 ? snap.get(n - 1) : "Booting";

            float rowY = y + 27f;
            Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 11);
            for (int i = start; i < n; i++) {
                boolean isLast = (i == n - 1);
                boolean isReady = isLast && "System ready".equalsIgnoreCase(snap.get(i));
                if (!isLast || isReady) {
                    // Completed stage: crisp vector emerald checkmark + text
                    g2.setColor(new Color(0x34D399));
                    g2.setStroke(new BasicStroke(1.65f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    Path2D.Float chk = new Path2D.Float();
                    chk.moveTo(x + 14.5f, rowY - 3.5f);
                    chk.lineTo(x + 17.5f, rowY - 0.5f);
                    chk.lineTo(x + 23.0f, rowY - 6.8f);
                    g2.draw(chk);
                    g2.setFont(mono);
                    g2.setColor(isReady ? new Color(0xA7F3D0) : Theme.TEXT2);
                    g2.drawString(fitText(g2, snap.get(i), cw - 48f), x + 34f, rowY);
                } else {
                    // Active stage: pulsing cyan/violet dot + bright text
                    float p = 0.55f + 0.45f * (float) Math.sin(ms * 0.008f);
                    g2.setColor(Theme.alpha(new Color(0x38BDF8), 0.35 * p));
                    g2.fill(new Ellipse2D.Float(x + 12f, rowY - 9f, 12f, 12f));
                    g2.setColor(Theme.mix(new Color(0x38BDF8), new Color(0xA855F7), p * 0.5f));
                    g2.fill(new Ellipse2D.Float(x + 15f, rowY - 6f, 6f, 6f));
                    g2.setFont(mono);
                    g2.setColor(Theme.TEXT);
                    g2.drawString(fitText(g2, snap.get(i) + "\u2026", cw - 48f), x + 34f, rowY);
                }
                rowY += 25f;
            }
            return active;
        }

        private String fitText(Graphics2D g2, String s, float maxW) {
            FontMetrics fm = g2.getFontMetrics();
            if (fm.stringWidth(s) <= maxW) return s;
            String t = s;
            while (t.length() > 3 && fm.stringWidth(t + "\u2026") > maxW) t = t.substring(0, t.length() - 1);
            return t + "\u2026";
        }

        /* ---- sleek 4px progress track + stage name + tabular % ---- */
        private void paintProgress(Graphics2D g2, int w, float t, String stageName) {
            float x = 36f, barW = w - 72f, barH = 4f, y = 392f;
            float e = t < 0.5f ? 2f * t * t : 1f - (float) Math.pow(-2f * t + 2f, 2f) / 2f;
            int pct = Math.min(100, Math.max(0, Math.round(e * 100f)));

            g2.setFont(Fnt.get(Font.PLAIN, 11f));
            g2.setColor(Theme.TEXT2);
            g2.drawString(fitText(g2, stageName, barW - 48f), x, 380f);

            String pctStr = pct + "%";
            g2.setFont(new Font(Font.MONOSPACED, Font.BOLD, 11));
            g2.setColor(new Color(0xCBD5E1));
            FontMetrics pfm = g2.getFontMetrics();
            g2.drawString(pctStr, x + barW - pfm.stringWidth(pctStr), 380f);

            g2.setColor(new Color(255, 255, 255, 20));
            g2.fill(new RoundRectangle2D.Float(x, y, barW, barH, barH, barH));

            float fw = Math.max(barH, barW * e);
            g2.setPaint(new LinearGradientPaint(
                    x, y, x + barW, y,
                    new float[]{0f, 0.35f, 0.70f, 1f},
                    new Color[]{new Color(0x38BDF8), new Color(0x6366F1),
                                new Color(0xA855F7), new Color(0xEC4899)}));
            g2.fill(new RoundRectangle2D.Float(x, y, fw, barH, barH, barH));

            float sheen = x + ((System.nanoTime() / 1_000_000L) % 1400L) / 1400f * barW;
            if (sheen < x + fw) {
                g2.setPaint(new LinearGradientPaint(
                        Math.max(x, sheen - 34f), y, Math.min(x + fw, sheen + 34f), y,
                        new float[]{0f, 0.5f, 1f},
                        new Color[]{new Color(255, 255, 255, 0),
                                    new Color(255, 255, 255, 130),
                                    new Color(255, 255, 255, 0)}));
                g2.fill(new RoundRectangle2D.Float(x, y, fw, barH, barH, barH));
            }

            // Quiet centered micro-footer inside bottom margin
            String foot = main.APP_VERSION + " \u00B7 " + main.APP_COMPANY;
            g2.setFont(Fnt.get(Font.PLAIN, 11f));
            g2.setColor(new Color(148, 163, 184, 148));
            FontMetrics ffm = g2.getFontMetrics();
            g2.drawString(foot, (w - ffm.stringWidth(foot)) / 2f, 422f);
        }
    }
}

/* =============================================================== */
/*  THEME + FONTS                                                  */
/* =============================================================== */

final class Theme {
    static final Color BG       = new Color(0x04030A);
    static final Color TEXT     = new Color(0xEEF0F7);
    static final Color TEXT2    = new Color(0x9A9CB4);
    static final Color TEXT3    = new Color(0x5F6178);
    static final Color TEXT_DIM = new Color(0x63657D);
    static final Color GREY     = new Color(0x43455A);

    static final Color[] PAL_A = {
        new Color(0x3D7BFF), new Color(0x5F6BFF), new Color(0x8F5BFF),
        new Color(0xC44DFF), new Color(0xFF4FD0), new Color(0xFF9AE9)
    };
    static final Color[] PAL_B = {
        new Color(0x5AD7FF), new Color(0x55A0FF), new Color(0x6E78FF),
        new Color(0xA05FFF), new Color(0xDC4BFF), new Color(0xFF73EE)
    };
    static final float[] PAL_FR = {0f, 0.22f, 0.44f, 0.64f, 0.84f, 1f};

    static Color mix(Color a, Color b, float t) {
        if (t < 0) t = 0; else if (t > 1) t = 1;
        return new Color(
            clamp255(a.getRed()   + (b.getRed()   - a.getRed())   * t),
            clamp255(a.getGreen() + (b.getGreen() - a.getGreen()) * t),
            clamp255(a.getBlue()  + (b.getBlue()  - a.getBlue())  * t),
            clamp255(a.getAlpha() + (b.getAlpha() - a.getAlpha()) * t));
    }
    static int clamp255(double v) {
        int i = (int) Math.round(v);
        return i < 0 ? 0 : i > 255 ? 255 : i;
    }
    static Color alpha(Color c, double a) {
        if (a < 0) a = 0; else if (a > 1) a = 1;
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), (int) (a * 255));
    }
    static Color[] palette(float t) {
        Color[] out = new Color[PAL_A.length];
        for (int i = 0; i < out.length; i++) out[i] = mix(PAL_A[i], PAL_B[i], t);
        return out;
    }
}

final class Fnt {
    static final String FAM;
    static {
        String pick = "SansSerif";
        try {
            String[] prefer = {"Segoe UI Variable Display", "Segoe UI", "Inter",
                               "Helvetica Neue", "SF Pro Text", "Arial"};
            List<String> avail = Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment()
                                   .getAvailableFontFamilyNames());
            for (String p : prefer) if (avail.contains(p)) { pick = p; break; }
        } catch (Throwable ignored) {}
        FAM = pick;
    }
    static Font get(int style, float size) {
        return new Font(FAM, style, Math.max(9, Math.round(size)));
    }
}

/* =============================================================== */
/*  FIRST-RUN SETUP -- independent free-tier BYOK setup            */
/* =============================================================== */

@SuppressWarnings("serial")
class SetupWindow extends JFrame {

    private static final String GOOGLE_KEY_URL     = "https://aistudio.google.com/apikey";
    private static final String OPENROUTER_KEY_URL = "https://openrouter.ai/keys";

    private final KeyCard googleCard;
    private final KeyCard openrouterCard;
    private final JLabel error = new JLabel(" ");
    private final SetupButton launchBtn;
    private final boolean changing;

    SetupWindow(boolean changing) {
        super(main.APP_NAME);
        this.changing = changing;
        setUndecorated(true);
        setDefaultCloseOperation(changing ? DISPOSE_ON_CLOSE : EXIT_ON_CLOSE);
        setBackground(Theme.BG);
        setSize(620, 540);
        setResizable(false);
        setLocationRelativeTo(null);
        try { setIconImages(BrandLogo.getWindowIcons()); } catch (Throwable ignored) {}
        if (changing) setAlwaysOnTop(true);

        googleCard = new KeyCard(
                "Google AI Studio (Optional)",
                "Gemini 3.8 Flash \u00B7 Voice STT \u00B7 Vision",
                "AIza...",
                "Get free key at aistudio.google.com \u2192",
                GOOGLE_KEY_URL,
                Prefs.getString("googleKey", ""),
                this::testGoogleKey);

        openrouterCard = new KeyCard(
                "OpenRouter (Optional)",
                "Nemotron 3.5 Super VL \u00B7 Fish Audio TTS",
                "sk-or-...",
                "Get free key at openrouter.ai/keys \u2192",
                OPENROUTER_KEY_URL,
                Prefs.getString("openrouterKey", ""),
                this::testOpenRouterKey);

        launchBtn = new SetupButton(changing ? "Save & Restart" : "Launch PROTON", true);
        launchBtn.addActionListener(e -> submit());

        JPanel root = new SetupPanel();
        root.setLayout(new GridBagLayout());
        root.add(buildContent());
        setContentPane(root);

        javax.swing.event.DocumentListener dl = new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { syncValidity(true); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { syncValidity(true); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { syncValidity(true); }
        };
        googleCard.field.getDocument().addDocumentListener(dl);
        openrouterCard.field.getDocument().addDocumentListener(dl);

        KeyListener enterKey = new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ENTER) submit();
            }
        };
        googleCard.field.addKeyListener(enterKey);
        openrouterCard.field.addKeyListener(enterKey);

        syncValidity(false);

        getRootPane().registerKeyboardAction(e -> {
            dispose();
            if (!changing) System.exit(0);
        }, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
    }

    private JPanel buildContent() {
        JPanel box = new JPanel();
        box.setOpaque(false);
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        box.setPreferredSize(new Dimension(520, 476));
        box.setMaximumSize(new Dimension(520, 476));

        JPanel header = new JPanel(new BorderLayout(12, 0));
        header.setOpaque(false);
        header.setAlignmentX(Component.LEFT_ALIGNMENT);
        header.setMaximumSize(new Dimension(520, 56));
        JComponent logoBadge = new JComponent() {
            { setPreferredSize(new Dimension(46, 46)); setMinimumSize(new Dimension(46, 46)); }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setPaint(new RadialGradientPaint(new Point2D.Float(23, 23), 23f,
                        new float[]{0f, 1f},
                        new Color[]{Theme.alpha(new Color(0x38BDF8), 0.25), new Color(0, 0, 0, 0)}));
                g2.fill(new Ellipse2D.Float(0, 0, 46, 46));
                BrandLogo.drawSharp(g2, 3, 3, 40);
                g2.dispose();
            }
        };
        JPanel hdrText = new JPanel();
        hdrText.setOpaque(false);
        hdrText.setLayout(new BoxLayout(hdrText, BoxLayout.Y_AXIS));
        JLabel kicker = label("FREE BYOK SETUP", Font.BOLD, 9.5f, new Color(0x8D95C9));
        kicker.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel title = label("Connect your AI keys", Font.BOLD, 22f, Theme.TEXT);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        hdrText.add(kicker);
        hdrText.add(Box.createVerticalStrut(2));
        hdrText.add(title);
        header.add(logoBadge, BorderLayout.WEST);
        header.add(hdrText, BorderLayout.CENTER);

        JLabel sub = label("Add one or both free API keys \u2014 stored locally in ~/.proton-ai.properties.",
                Font.PLAIN, 11.5f, Theme.TEXT2);
        sub.setAlignmentX(Component.LEFT_ALIGNMENT);

        error.setFont(Fnt.get(Font.PLAIN, 10.5f));
        error.setForeground(new Color(0xFF7A9A));
        error.setAlignmentX(Component.LEFT_ALIGNMENT);

        JPanel actions = new JPanel(new BorderLayout());
        actions.setOpaque(false);
        actions.setAlignmentX(Component.LEFT_ALIGNMENT);
        actions.setMaximumSize(new Dimension(520, 42));
        if (changing) {
            SetupButton cancel = new SetupButton("Cancel", false);
            cancel.addActionListener(e -> dispose());
            actions.add(cancel, BorderLayout.WEST);
        }
        actions.add(launchBtn, BorderLayout.EAST);

        JLabel footer = label(main.APP_COPYRIGHT + " \u00B7 " + main.APP_VERSION,
                Font.PLAIN, 10.5f, new Color(148, 163, 184, 150));
        footer.setHorizontalAlignment(SwingConstants.CENTER);
        footer.setAlignmentX(Component.LEFT_ALIGNMENT);
        footer.setMaximumSize(new Dimension(520, 18));

        box.add(header);
        box.add(Box.createVerticalStrut(6));
        box.add(sub);
        box.add(Box.createVerticalStrut(14));
        box.add(googleCard);
        box.add(Box.createVerticalStrut(10));
        box.add(openrouterCard);
        box.add(Box.createVerticalStrut(8));
        box.add(error);
        box.add(Box.createVerticalStrut(6));
        box.add(actions);
        box.add(Box.createVerticalStrut(10));
        box.add(footer);
        return box;
    }

    private void syncValidity(boolean showEmptyErr) {
        String g = googleCard.getKey();
        String o = openrouterCard.getKey();
        boolean hasAny = !g.isEmpty() || !o.isEmpty();
        launchBtn.setEnabled(hasAny);
        if (hasAny) {
            error.setText(" ");
        } else if (showEmptyErr) {
            error.setText("Add at least one free API key (Google or OpenRouter) to continue.");
        }
        launchBtn.repaint();
    }

    private void submit() {
        String g = main.cleanKey(googleCard.getKey());
        String o = main.cleanKey(openrouterCard.getKey());
        if (g.isEmpty() && o.isEmpty()) {
            error.setText("Add at least one free API key (Google or OpenRouter) to continue.");
            launchBtn.setEnabled(false);
            return;
        }
        Prefs.setString("googleKey", g.isEmpty() ? null : g);
        Prefs.setString("openrouterKey", o.isEmpty() ? null : o);
        main.googleKey = g;
        main.openrouterKey = o;
        dispose();
        if (changing) main.restartApp();
        else main.launchMain();
    }

    private String[] testGoogleKey(String key) {
        try {
            String url = Brain.GOOGLE_BASE + "/models?key=" + URLEncoder.encode(key, "UTF-8");
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            int code = c.getResponseCode();
            if (code == 200) {
                try (InputStream in = c.getInputStream()) { Brain.readStr(in); }
                return new String[]{"ok", "\u2713 Valid"};
            }
            String err = "";
            try (InputStream in = c.getErrorStream()) { err = Brain.readStr(in); } catch (Throwable ignored) {}
            return new String[]{"err", "Invalid (" + code + ")" + (err.isEmpty() ? "" : "")};
        } catch (Throwable t) {
            return new String[]{"err", "Connection failed"};
        }
    }

    private String[] testOpenRouterKey(String key) {
        try {
            HttpURLConnection c = (HttpURLConnection)
                    URI.create(Brain.OPENROUTER_BASE + "/auth/key").toURL().openConnection();
            c.setRequestMethod("GET");
            c.setRequestProperty("Authorization", "Bearer " + key);
            c.setRequestProperty("HTTP-Referer", Brain.OR_REFERER);
            c.setRequestProperty("X-Title", Brain.OR_TITLE);
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            int code = c.getResponseCode();
            if (code == 200) {
                try (InputStream in = c.getInputStream()) { Brain.readStr(in); }
                return new String[]{"ok", "\u2713 Valid"};
            }
            return new String[]{"err", "Invalid (" + code + ")"};
        } catch (Throwable t) {
            return new String[]{"err", "Connection failed"};
        }
    }

    private static JLabel label(String text, int style, float size, Color color) {
        JLabel l = new JLabel(text);
        l.setFont(Fnt.get(style, size));
        l.setForeground(color);
        return l;
    }

    private static void openUrl(String url) {
        try {
            if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI.create(url));
        } catch (Throwable ignored) {}
    }

    /** Provider card with capability badge, masked key field, eye toggle, Test button, and link. */
    @SuppressWarnings("serial")
    private static final class KeyCard extends JPanel {
        final KeyPasswordField field;
        private final JLabel status = new JLabel(" ");
        private final SmallButton testBtn = new SmallButton("Test");
        private final EyeButton eyeBtn;

        KeyCard(String title, String badge, String placeholder, String linkText,
                String url, String initial, java.util.function.Function<String, String[]> tester) {
            setOpaque(false);
            setAlignmentX(Component.LEFT_ALIGNMENT);
            setMaximumSize(new Dimension(520, 128));
            setPreferredSize(new Dimension(520, 128));
            setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
            setBorder(new EmptyBorder(13, 16, 11, 16));

            JPanel top = new JPanel(new BorderLayout(8, 0));
            top.setOpaque(false);
            top.setAlignmentX(Component.LEFT_ALIGNMENT);
            top.setMaximumSize(new Dimension(488, 22));
            JLabel tl = label(title, Font.BOLD, 12.5f, Theme.TEXT);
            BadgeLabel bl = new BadgeLabel(badge);
            top.add(tl, BorderLayout.WEST);
            top.add(bl, BorderLayout.EAST);

            field = new KeyPasswordField(placeholder);
            field.setText(initial == null ? "" : initial);
            eyeBtn = new EyeButton(field);

            JPanel fieldWrap = new JPanel(new BorderLayout(0, 0));
            fieldWrap.setOpaque(true);
            fieldWrap.setBackground(new Color(0x141222));
            fieldWrap.setBorder(BorderFactory.createLineBorder(new Color(255, 255, 255, 34), 1, true));
            fieldWrap.add(field, BorderLayout.CENTER);
            fieldWrap.add(eyeBtn, BorderLayout.EAST);

            JPanel inputRow = new JPanel(new BorderLayout(8, 0));
            inputRow.setOpaque(false);
            inputRow.setAlignmentX(Component.LEFT_ALIGNMENT);
            inputRow.setMaximumSize(new Dimension(488, 38));
            inputRow.setPreferredSize(new Dimension(488, 38));
            inputRow.add(fieldWrap, BorderLayout.CENTER);
            inputRow.add(testBtn, BorderLayout.EAST);

            JPanel foot = new JPanel(new BorderLayout(8, 0));
            foot.setOpaque(false);
            foot.setAlignmentX(Component.LEFT_ALIGNMENT);
            foot.setMaximumSize(new Dimension(488, 18));
            JLabel link = label(linkText, Font.PLAIN, 10.5f, Theme.TEXT3);
            link.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            link.addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { link.setForeground(new Color(0xB8C2FF)); }
                @Override public void mouseExited(MouseEvent e) { link.setForeground(Theme.TEXT3); }
                @Override public void mouseClicked(MouseEvent e) { openUrl(url); }
            });
            status.setFont(Fnt.get(Font.BOLD, 10.5f));
            status.setHorizontalAlignment(SwingConstants.RIGHT);
            foot.add(link, BorderLayout.WEST);
            foot.add(status, BorderLayout.EAST);

            testBtn.addActionListener(e -> {
                String k = getKey();
                if (k.isEmpty()) {
                    status.setForeground(new Color(0xFF7A9A));
                    status.setText("Enter key first");
                    return;
                }
                testBtn.setEnabled(false);
                status.setForeground(Theme.TEXT2);
                status.setText("Testing\u2026");
                Thread th = new Thread(() -> {
                    String[] res = tester.apply(k);
                    SwingUtilities.invokeLater(() -> {
                        testBtn.setEnabled(true);
                        boolean ok = "ok".equals(res[0]);
                        status.setForeground(ok ? new Color(0x3DDC97) : new Color(0xFF7A9A));
                        status.setText(res[1]);
                    });
                }, "proton-key-test");
                th.setDaemon(true);
                th.start();
            });

            add(top);
            add(Box.createVerticalStrut(9));
            add(inputRow);
            add(Box.createVerticalStrut(8));
            add(foot);
        }

        String getKey() {
            char[] pw = field.getPassword();
            return pw == null ? "" : new String(pw).trim();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 16, 16);
                g2.setColor(new Color(255, 255, 255, 9));
                g2.fill(rr);
                g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 10),
                        0, h, new Color(255, 255, 255, 2)));
                g2.fill(rr);
                g2.setColor(new Color(255, 255, 255, 28));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
            } finally {
                g2.dispose();
            }
            super.paintComponent(g);
        }
    }

    @SuppressWarnings("serial")
    private static final class BadgeLabel extends JLabel {
        BadgeLabel(String text) {
            super(text);
            setFont(Fnt.get(Font.PLAIN, 9.5f));
            setForeground(new Color(0xC6CBFF));
            setBorder(new EmptyBorder(2, 9, 2, 9));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                g2.setColor(new Color(109, 107, 255, 34));
                g2.fill(rr);
                g2.setColor(new Color(168, 140, 255, 65));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
            } finally {
                g2.dispose();
            }
            super.paintComponent(g);
        }
    }

    @SuppressWarnings("serial")
    private static final class KeyPasswordField extends JPasswordField {
        private final String placeholder;
        KeyPasswordField(String placeholder) {
            this.placeholder = placeholder;
            setOpaque(false);
            setEchoChar('\u2022');
            setForeground(Theme.TEXT);
            setCaretColor(Theme.TEXT);
            setFont(Fnt.get(Font.PLAIN, 12.5f));
            setBorder(new EmptyBorder(8, 12, 8, 6));
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (getPassword().length == 0) {
                Graphics2D g2 = (Graphics2D) g.create();
                try {
                    g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    g2.setFont(getFont());
                    g2.setColor(Theme.TEXT3);
                    FontMetrics fm = g2.getFontMetrics();
                    int y = (getHeight() + fm.getAscent() - fm.getDescent()) / 2;
                    g2.drawString(placeholder, 12, y);
                } finally {
                    g2.dispose();
                }
            }
        }
    }

    @SuppressWarnings("serial")
    private static final class EyeButton extends JButton {
        private boolean shown = false;
        EyeButton(KeyPasswordField target) {
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setPreferredSize(new Dimension(36, 36));
            setToolTipText("Show/Hide key");
            addActionListener(e -> {
                shown = !shown;
                target.setEchoChar(shown ? (char) 0 : '\u2022');
                repaint();
            });
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                float cx = w / 2f, cy = h / 2f;
                boolean hover = getModel().isRollover();
                g2.setColor(shown ? new Color(0xC6CBFF) : (hover ? Theme.TEXT : Theme.TEXT2));
                g2.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                Path2D eye = new Path2D.Float();
                eye.moveTo(cx - 7.5f, cy);
                eye.quadTo(cx, cy - 5.5f, cx + 7.5f, cy);
                eye.quadTo(cx, cy + 5.5f, cx - 7.5f, cy);
                g2.draw(eye);
                g2.fill(new Ellipse2D.Float(cx - 2.2f, cy - 2.2f, 4.4f, 4.4f));
                if (!shown) {
                    g2.draw(new Line2D.Float(cx - 6.5f, cy + 5.5f, cx + 6.5f, cy - 5.5f));
                }
            } finally {
                g2.dispose();
            }
        }
    }

    @SuppressWarnings("serial")
    private static final class SmallButton extends JButton {
        SmallButton(String text) {
            super(text);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setPreferredSize(new Dimension(62, 38));
            setMinimumSize(new Dimension(62, 38));
            setMaximumSize(new Dimension(62, 38));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                boolean hover = isEnabled() && getModel().isRollover();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 10, 10);
                g2.setColor(new Color(255, 255, 255, hover ? 22 : 12));
                g2.fill(rr);
                g2.setColor(new Color(255, 255, 255, hover ? 56 : 32));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.setFont(Fnt.get(Font.BOLD, 11.5f));
                g2.setColor(isEnabled() ? Theme.TEXT : Theme.TEXT3);
                FontMetrics fm = g2.getFontMetrics();
                String t = getText();
                g2.drawString(t, (w - fm.stringWidth(t)) / 2,
                        (h + fm.getAscent() - fm.getDescent()) / 2);
            } finally {
                g2.dispose();
            }
        }
    }

    /** Primary / secondary pill button. */
    @SuppressWarnings("serial")
    static final class SetupButton extends JButton {
        private final String title;
        private final boolean primary;

        SetupButton(String title, boolean primary) {
            this.title = title;
            this.primary = primary;
            setText("");
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            int w = primary ? 160 : 96;
            setPreferredSize(new Dimension(w, 40));
            setMaximumSize(new Dimension(w, 40));
            getAccessibleContext().setAccessibleName(title);
        }

        @Override
        public void setEnabled(boolean b) {
            super.setEnabled(b);
            setCursor(Cursor.getPredefinedCursor(b ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                boolean en = isEnabled();
                boolean hover = en && getModel().isRollover();
                boolean press = en && getModel().isPressed();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);

                if (primary && en) {
                    g2.setPaint(new LinearGradientPaint(
                            new Point2D.Float(0, 0), new Point2D.Float(w, h),
                            new float[]{0f, 0.5f, 1f},
                            new Color[]{new Color(0x3D7BFF), new Color(0xA855F7), new Color(0xFF4DD0)}));
                    g2.fill(rr);
                    g2.setColor(new Color(255, 255, 255, hover ? 72 : 42));
                    g2.draw(rr);
                } else {
                    g2.setColor(new Color(255, 255, 255, hover ? 20 : 10));
                    g2.fill(rr);
                    g2.setColor(new Color(255, 255, 255, hover ? 46 : 24));
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(rr);
                }
                if (press) {
                    g2.setColor(new Color(0, 0, 0, 40));
                    g2.fill(rr);
                }
                g2.setFont(Fnt.get(Font.BOLD, 12.5f));
                g2.setColor(en ? Color.WHITE : Theme.TEXT3);
                FontMetrics fm = g2.getFontMetrics();
                int tx = (w - fm.stringWidth(title)) / 2;
                int ty = (h + fm.getAscent() - fm.getDescent()) / 2;
                g2.drawString(title, tx, ty);
            } finally {
                g2.dispose();
            }
        }
    }

    /** Paints the aurora backdrop, liquid-glass card, and supports window dragging. */
    @SuppressWarnings("serial")
    private final class SetupPanel extends JPanel {
        private Point dragStart;
        SetupPanel() {
            setOpaque(true);
            setBackground(Theme.BG);
            MouseAdapter dragger = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) { dragStart = e.getPoint(); }
                @Override public void mouseDragged(MouseEvent e) {
                    if (dragStart == null) return;
                    Point p = SetupWindow.this.getLocation();
                    SetupWindow.this.setLocation(p.x + e.getX() - dragStart.x,
                                                 p.y + e.getY() - dragStart.y);
                }
            };
            addMouseListener(dragger);
            addMouseMotionListener(dragger);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                g2.setPaint(new GradientPaint(0, 0, new Color(0x0B0920), 0, h, Theme.BG));
                g2.fillRect(0, 0, w, h);

                g2.setPaint(new RadialGradientPaint(
                        new Point2D.Float(w * 0.20f, h * 0.16f), 290f,
                        new float[]{0f, 1f},
                        new Color[]{Theme.alpha(new Color(0x3D7BFF), 0.20), new Color(0, 0, 0, 0)}));
                g2.fill(new Ellipse2D.Float(w * 0.20f - 290f, h * 0.16f - 290f, 580f, 580f));

                g2.setPaint(new RadialGradientPaint(
                        new Point2D.Float(w * 0.84f, h * 0.86f), 270f,
                        new float[]{0f, 1f},
                        new Color[]{Theme.alpha(new Color(0xFF4DD0), 0.14), new Color(0, 0, 0, 0)}));
                g2.fill(new Ellipse2D.Float(w * 0.84f - 270f, h * 0.86f - 270f, 540f, 540f));

                RoundRectangle2D card = new RoundRectangle2D.Float(22.5f, 22.5f, w - 45f, h - 45f, 26, 26);
                g2.setColor(new Color(10, 8, 20, 236));
                g2.fill(card);
                g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 18),
                        0, h, new Color(255, 255, 255, 3)));
                g2.fill(card);
                g2.setColor(new Color(255, 255, 255, 34));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(card);
            } finally {
                g2.dispose();
            }
        }
    }
}

/* =============================================================== */
/*  SHARED STATE                                                   */
/* =============================================================== */

/** Dedicated operating modes: full workstation vs. hands-free voice coworker. */
enum AppMode { ASSISTANT, VOICE }

final class S {
    volatile float   liveLevel   = 0f;
    volatile float   targetLevel = 0f;
    float            level       = 0f;
    volatile boolean micActive = false;
    volatile boolean micLive   = false;
    volatile boolean micHeard  = false;   // user speech detected in this listen
    volatile boolean speaking  = false;   // assistant is speaking
    volatile AppMode mode = AppMode.ASSISTANT; // strict mode separation (spec 2A)
    volatile boolean continuousVoice = false;  // true only in VOICE mode
    volatile long    micStart  = 0L;
    volatile long    micLastData = 0L;

    volatile boolean thinking    = false;
    float            thinkPhase = 0f;
    double           thinkTime  = 0;

    double noiseT   = 0;
    double rotY     = 0;
    double ringTime = 0;

    boolean composerExpanded = false;
    float   composerExpand   = 0f;

    float  hintAlpha       = 1f;
    float  transcriptAlpha = 0f;
    float  transcriptTtl   = 0f;
    String transcript      = "";

    double simPhase = 0;

    long lastStatusHash = 0;

    // Corner Mini-Orb Companion HUD (PiP task mode) -- shared UI + worker state.
    volatile boolean companionMode  = false; // mini overlay visible, main hidden
    volatile boolean companionDone  = false; // emerald completion flash armed
    volatile long    companionDoneTime = 0L;
    volatile int     companionStep  = 0;     // 1-based active step
    volatile int     companionTotal = 0;
    volatile String  companionLabel = "";    // active action name
    volatile boolean abortTask       = false; // set by mini-orb click / Escape

    // Kinetic window morph (EDT only): 0.0 = fully expanded, 1.0 = fully mini.
    float morphProgress = 0f;
}

/* =============================================================== */
/*  WINDOW CHROME: resize border, title bar, window buttons        */
/* =============================================================== */

@SuppressWarnings("serial")
class ResizePanel extends JPanel {
    static final int B = 4;
    static final int C = 14;
    private final JFrame f;
    private int edge = 0;               // 1 left, 2 right, 4 top, 8 bottom
    private Point startScreen;
    private Rectangle startBounds;
    private boolean resizeEnabled = true;
    private boolean maximized = false;

    ResizePanel(JFrame f) {
        super(new BorderLayout());
        this.f = f;
        setOpaque(true);
        setBackground(Theme.BG);
        setBorder(new EmptyBorder(B, B, B, B));
        MouseAdapter ma = new MouseAdapter() {
            public void mouseMoved(MouseEvent e) {
                if (startScreen != null) return;
                setCursor(Cursor.getPredefinedCursor(cursorFor(hit(e.getPoint()))));
            }
            public void mouseExited(MouseEvent e) {
                if (startScreen == null) setCursor(Cursor.getDefaultCursor());
            }
            public void mousePressed(MouseEvent e) {
                edge = hit(e.getPoint());
                if (edge == 0) return;
                startScreen = e.getLocationOnScreen();
                startBounds = f.getBounds();
            }
            public void mouseDragged(MouseEvent e) {
                if (startScreen == null || edge == 0) return;
                Point cur = e.getLocationOnScreen();
                int dx = cur.x - startScreen.x, dy = cur.y - startScreen.y;
                Rectangle r = new Rectangle(startBounds);
                Dimension min = f.getMinimumSize();
                if ((edge & 1) != 0) {
                    int nw = Math.max(min.width, startBounds.width - dx);
                    r.x = startBounds.x + startBounds.width - nw;
                    r.width = nw;
                }
                if ((edge & 2) != 0) r.width = Math.max(min.width, startBounds.width + dx);
                if ((edge & 4) != 0) {
                    int nh = Math.max(min.height, startBounds.height - dy);
                    r.y = startBounds.y + startBounds.height - nh;
                    r.height = nh;
                }
                if ((edge & 8) != 0) r.height = Math.max(min.height, startBounds.height + dy);
                f.setBounds(r);
            }
            public void mouseReleased(MouseEvent e) { startScreen = null; edge = 0; }
        };
        addMouseListener(ma);
        addMouseMotionListener(ma);
    }

    void setMaximized(boolean m) {
        maximized = m;
        resizeEnabled = !m;
        int b = m ? 0 : B;
        setBorder(new EmptyBorder(b, b, b, b));
        setCursor(Cursor.getDefaultCursor());
        revalidate();
        repaint();
    }

    private int hit(Point p) {
        if (!resizeEnabled) return 0;
        int w = getWidth(), h = getHeight();
        boolean inBorder = p.x < B || p.x >= w - B || p.y < B || p.y >= h - B;
        if (!inBorder) return 0;
        boolean horizStrip = p.y < B || p.y >= h - B;
        boolean vertStrip  = p.x < B || p.x >= w - B;
        int m = 0;
        if (p.x < (horizStrip ? C : B)) m |= 1;
        if (p.x >= w - (horizStrip ? C : B)) m |= 2;
        if (p.y < (vertStrip ? C : B)) m |= 4;
        if (p.y >= h - (vertStrip ? C : B)) m |= 8;
        return m;
    }

    private int cursorFor(int m) {
        switch (m) {
            case 1:  return Cursor.W_RESIZE_CURSOR;
            case 2:  return Cursor.E_RESIZE_CURSOR;
            case 4:  return Cursor.N_RESIZE_CURSOR;
            case 8:  return Cursor.S_RESIZE_CURSOR;
            case 5:  return Cursor.NW_RESIZE_CURSOR;
            case 6:  return Cursor.NE_RESIZE_CURSOR;
            case 9:  return Cursor.SW_RESIZE_CURSOR;
            case 10: return Cursor.SE_RESIZE_CURSOR;
            default: return Cursor.DEFAULT_CURSOR;
        }
    }

    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        if (!maximized) {
            g.setColor(new Color(255, 255, 255, 30));
            g.drawRect(0, 0, getWidth() - 1, getHeight() - 1);
        }
    }
}

@SuppressWarnings("serial")
class WinButton extends JComponent {
    static final int MIN = 0, MAX = 1, CLOSE = 2;
    private final int kind;
    private final ProtonFrame f;
    private boolean hover = false, down = false;

    WinButton(int kind, ProtonFrame f) {
        this.kind = kind;
        this.f = f;
        setOpaque(false);
        setPreferredSize(new Dimension(46, 34));
        setCursor(Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR));
        ToolTipManager.sharedInstance().registerComponent(this);
        addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
            public void mouseExited(MouseEvent e)  { hover = false; down = false; repaint(); }
            public void mousePressed(MouseEvent e) { down = true; repaint(); }
            public void mouseReleased(MouseEvent e) {
                boolean fire = down && contains(e.getPoint());
                down = false;
                repaint();
                if (!fire) return;
                if (WinButton.this.kind == MIN) WinButton.this.f.minimizeWindow();
                else if (WinButton.this.kind == MAX) WinButton.this.f.toggleMaximize();
                else WinButton.this.f.closeRequest();
            }
        });
    }

    public String getToolTipText() {
        if (kind == MIN) return "Minimize";
        if (kind == MAX) return f.maximized ? "Restore" : "Maximize";
        return "Close";
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        int w = getWidth(), h = getHeight();
        boolean close = kind == CLOSE;
        if (hover) {
            if (close) g2.setColor(down ? new Color(0xB30F1E) : new Color(0xE81123));
            else g2.setColor(new Color(255, 255, 255, down ? 44 : 28));
            g2.fillRect(0, 0, w, h);
        }
        Color ic = (hover && close) ? Color.WHITE : new Color(0xC9CBDA);
        g2.setColor(ic);
        g2.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER));
        double cx = w / 2.0, cy = h / 2.0;
        if (kind == MIN) {
            g2.draw(new Line2D.Double(cx - 5, cy + 0.5, cx + 5, cy + 0.5));
        } else if (kind == MAX) {
            if (!f.maximized) {
                g2.draw(new Rectangle2D.Double(cx - 5, cy - 5, 10, 10));
            } else {
                Path2D back = new Path2D.Double();
                back.moveTo(cx - 2, cy - 3);
                back.lineTo(cx - 2, cy - 5.5);
                back.lineTo(cx + 5.5, cy - 5.5);
                back.lineTo(cx + 5.5, cy + 2);
                back.lineTo(cx + 3, cy + 2);
                g2.draw(back);
                g2.draw(new Rectangle2D.Double(cx - 5.5, cy - 3, 8, 8));
            }
        } else {
            g2.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.draw(new Line2D.Double(cx - 5, cy - 5, cx + 5, cy + 5));
            g2.draw(new Line2D.Double(cx + 5, cy - 5, cx - 5, cy + 5));
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class TitleBar extends JPanel {
    private final ProtonFrame f;
    final WinButton minB, maxB, closeB;
    private Point pressScreen, pressLoc;
    private double pressRatio = 0.5;

    TitleBar(ProtonFrame f) {
        this.f = f;
        setOpaque(false);
        setLayout(null);
        setPreferredSize(new Dimension(100, 34));
        minB   = new WinButton(WinButton.MIN, f);
        maxB   = new WinButton(WinButton.MAX, f);
        closeB = new WinButton(WinButton.CLOSE, f);
        add(minB); add(maxB); add(closeB);

        MouseAdapter ma = new MouseAdapter() {
            public void mousePressed(MouseEvent e) {
                if (!SwingUtilities.isLeftMouseButton(e)) return;
                pressScreen = e.getLocationOnScreen();
                pressLoc = TitleBar.this.f.getLocation();
                pressRatio = (double) e.getX() / Math.max(1, getWidth());
            }
            public void mouseDragged(MouseEvent e) {
                if (pressScreen == null) return;
                Point cur = e.getLocationOnScreen();
                if (TitleBar.this.f.maximized) {
                    if (pressScreen.distance(cur) < 4) return;
                    TitleBar.this.f.restoreForDrag(cur, pressRatio, e.getY());
                    pressLoc = TitleBar.this.f.getLocation();
                    pressScreen = cur;
                    return;
                }
                TitleBar.this.f.setLocation(pressLoc.x + cur.x - pressScreen.x,
                                            pressLoc.y + cur.y - pressScreen.y);
            }
            public void mouseReleased(MouseEvent e) { pressScreen = null; }
            public void mouseClicked(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e) && e.getClickCount() == 2)
                    TitleBar.this.f.toggleMaximize();
            }
        };
        addMouseListener(ma);
        addMouseMotionListener(ma);
    }

    public void doLayout() {
        int w = getWidth(), h = getHeight(), bw = 46;
        closeB.setBounds(w - bw, 0, bw, h);
        maxB.setBounds(w - 2 * bw, 0, bw, h);
        minB.setBounds(w - 3 * bw, 0, bw, h);
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();
        // Kinetic morph: peripheral chrome cross-fades as the window compresses.
        float fade = 1f - f.s.morphProgress;
        if (fade <= 0.01f) { g2.dispose(); return; }
        if (fade < 1f) g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, fade));
        g2.setColor(new Color(0, 0, 0, 70));
        g2.fillRect(0, 0, w, h);
        g2.setColor(new Color(255, 255, 255, 14));
        g2.drawLine(0, h - 1, w, h - 1);

        int ly = (h - 20) / 2;
        BrandLogo.drawSharp(g2, 12, ly, 20);

        g2.setFont(Fnt.get(Font.BOLD, 12f));
        FontMetrics fm = g2.getFontMetrics();
        g2.setColor(new Color(0xC3C5D6));
        g2.drawString("Proton AI", 40, (h + fm.getAscent() - fm.getDescent()) / 2);
        g2.dispose();
    }
}

/* =============================================================== */
/*  PROTON FRAME                                                   */
/* =============================================================== */

@SuppressWarnings("serial")
class ProtonFrame extends JFrame {

    final S s = new S();
    final Brain brain = new Brain(main.googleKey, main.openrouterKey);
    volatile boolean siriActive = false; // Siri wake overlay owns audio + visuals
    {
        // Background skills (monitors) speak up through here: pop-up always, voice only when Proton is idle.
        brain.sayAloud = msg -> {
            if (!s.micActive && !s.speaking && !s.thinking && !siriActive) {
                s.speaking = true;
                try { brain.speak(msg); }
                finally { s.speaking = false; }
            }
        };
        brain.alertSpeaker = msg -> {
            MemoryToast.show("Skill alert", msg, 2);
            if (!s.micActive && !s.speaking && !s.thinking && !siriActive) {
                s.speaking = true;
                try { brain.speak(msg); }
                finally { s.speaking = false; }
            }
        };
    }

    private final AmbientPanel ambient;
    private final RailPanel    rail;
    private final TopBar       topBar;
    private final TitleBar     titleBar;
    private final ResizePanel  shell;
    private final StagePanel   stage;
    private final OrbPanel     orb;
    private final StatusPanel  status;
    private final DockPanel    dock;
    private final ComposerPanel composer;
    private final GlassOverlay glass;

    private javax.swing.Timer ticker;
    private long  lastNanos = 0L;
    private MicCapture micThread;

    boolean maximized = false;
    private Rectangle normalBounds;
    private volatile int queryGen = 0;

    // Corner Mini-Orb Companion HUD state (main window handoff).
    private MiniCompanionOverlay companion;
    private Rectangle companionSavedBounds;

    // Settings card + "Hey Proton" wake word + system tray.
    private SettingsPanel settingsPanel;
    private WakeListener wake;
    private WHotkey wHotkey;
    private TrayIcon trayIcon;
    private volatile boolean inTray = false;

    // Siri-style wake activation overlay (never opens the main window).
    private SiriOverlay siri;

    ProtonFrame() {
        super(main.APP_NAME);
        setUndecorated(true);
        setBackground(Theme.BG);
        try { setIconImages(BrandLogo.getWindowIcons()); } catch (Throwable ignored) {}
        setMinimumSize(new Dimension(780, 500));
        setSize(1000, 600);
        setLocationRelativeTo(null);
        normalBounds = getBounds();
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);

        glass = new GlassOverlay(s);
        setGlassPane(glass);
        glass.setVisible(true);

        ambient  = new AmbientPanel();
        titleBar = new TitleBar(this);
        rail     = new RailPanel(s, glass);
        topBar   = new TopBar(s);
        stage    = new StagePanel(s);
        dock     = new DockPanel(s);
        orb      = stage.orb;
        status   = stage.status;
        composer = dock.composer;

        ambient.setLayout(new BorderLayout());
        ambient.add(titleBar, BorderLayout.NORTH);
        ambient.add(rail, BorderLayout.WEST);

        JPanel center = new JPanel(new BorderLayout());
        center.setOpaque(false);
        center.add(topBar, BorderLayout.NORTH);
        center.add(stage,  BorderLayout.CENTER);
        center.add(dock,   BorderLayout.SOUTH);
        ambient.add(center, BorderLayout.CENTER);

        shell = new ResizePanel(this);
        shell.add(ambient, BorderLayout.CENTER);
        setContentPane(shell);

        wireEvents();
        wireCompanionHooks();
        brain.debugThinking = on -> SwingUtilities.invokeLater(() -> setThinking(on));

        addWindowListener(new WindowAdapter() {
            public void windowClosing(WindowEvent e) { closeRequest(); }
        });

        lastNanos = System.nanoTime();
        ticker = new javax.swing.Timer(16, e -> tick());
        ticker.setCoalesce(true);
        ticker.start();

        if (!brain.hasKey()) {
            s.transcript = "\u201C add your API keys in Settings to get started \u201D";
            s.transcriptTtl = 30f;
        }

        if (Prefs.getBool("wake", false)) SwingUtilities.invokeLater(this::startWake);
    }

    /* ---------- window controls ---------- */

    void minimizeWindow() { setExtendedState(Frame.ICONIFIED); }

    void toggleMaximize() {
        if (maximized) {
            maximized = false;
            shell.setMaximized(false);
            setBounds(normalBounds);
        } else {
            normalBounds = getBounds();
            Rectangle r;
            GraphicsConfiguration gc = getGraphicsConfiguration();
            if (gc != null) {
                Rectangle sb = gc.getBounds();
                Insets in = Toolkit.getDefaultToolkit().getScreenInsets(gc);
                r = new Rectangle(sb.x + in.left, sb.y + in.top,
                                  sb.width - in.left - in.right,
                                  sb.height - in.top - in.bottom);
            } else {
                r = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            }
            maximized = true;
            shell.setMaximized(true);
            setBounds(r);
        }
        titleBar.repaint();
        shell.revalidate();
        shell.repaint();
    }

    void restoreForDrag(Point cur, double ratio, int yInBar) {
        maximized = false;
        shell.setMaximized(false);
        Rectangle nb = normalBounds;
        setBounds(cur.x - (int) (nb.width * ratio),
                  cur.y - ResizePanel.B - yInBar,
                  nb.width, nb.height);
        titleBar.repaint();
        shell.revalidate();
    }

    private void wireEvents() {
        JRootPane rp = getRootPane();
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke("ESCAPE"), "esc");
        rp.getActionMap().put("esc", new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                if (settingsPanel != null && settingsPanel.isVisible()) { closeSettings(); return; }
                // Companion HUD: Escape aborts the task and restores immediately.
                if (s.companionMode || s.abortTask) {
                    abortCompanion();
                    if (s.mode == AppMode.VOICE) setAssistantMode();
                    return;
                }
                if (companion != null && companion.isVisible()) {
                    abortCompanion();
                    if (s.mode == AppMode.VOICE) setAssistantMode();
                    return;
                }
                // Voice Mode exit: cancel listening, restore dock, back to Assistant.
                if (s.mode == AppMode.VOICE) { setAssistantMode(); return; }
                if (s.composerExpanded) collapseComposer();
                else closeRequest();
            }
        });
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke('/'), "focusInput");
        rp.getActionMap().put("focusInput", new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                if (s.mode == AppMode.VOICE) return; // voice stage has no text bar
                expandComposer();
                composer.input.requestFocusInWindow();
            }
        });
        // Mini-orb click aborts the running task and morphs back immediately.
        orb.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (s.morphProgress > 0.85f || s.companionMode) abortCompanion();
            }
        });
    }

    /* ---- Strict mode separation: Assistant workstation vs. Voice coworker ---- */

    /** Assistant Mode: full workstation, single-turn mic, dock/composer visible. */
    void setAssistantMode() {
        if (s.mode == AppMode.ASSISTANT && !s.micActive && dock.isVisible()) {
            rail.setModeMarker(0);
            return;
        }
        s.mode = AppMode.ASSISTANT;
        s.continuousVoice = false;
        queryGen++; // invalidate pending STT / brain turns from Voice Mode
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        MicCapture t = micThread;
        micThread = null;
        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        if (t != null) t.stopCapture();
        composer.mic.setActive(false);
        if (!dock.isVisible()) {
            dock.setVisible(true);
            dock.revalidate();
            dock.repaint();
        }
        rail.setModeMarker(0);
        s.transcript = "\u201C assistant mode \u201D";
        s.transcriptTtl = 2f;
    }

    /** Voice Mode: dedicated voice stage, dock hidden, continuous auto-rearm loop. */
    void setVoiceMode() {
        if (s.mode == AppMode.VOICE) {
            if (!s.micActive) startMic(); // re-arm if idle
            rail.setModeMarker(1);
            return;
        }
        s.mode = AppMode.VOICE;
        s.continuousVoice = true;
        collapseComposer();
        if (dock.isVisible()) {
            dock.setVisible(false);
            dock.revalidate();
            dock.repaint();
        }
        rail.setModeMarker(1);
        s.transcript = "\u201C voice mode -- listening \u201D";
        s.transcriptTtl = 3f;
        startMic(); // immediately begins listening upon switching
    }

    /* ---- Corner Mini-Orb Companion HUD lifecycle (PiP task mode) ---- */

    private void wireCompanionHooks() {
        final ProtonFrame self = this;
        brain.companion = new Brain.CompanionHooks() {
            public boolean shouldAccompany(int stepCount) {
                // Reflex (<10ms) already bypassed Brain.process; any LLM plan
                // with real steps gets the corner treatment. During a Siri wake
                // conversation the floating orb owns the stage instead.
                return !siriActive && stepCount > 0;
            }
            public void enter(int totalSteps) { self.enterCompanionMode(totalSteps); }
            public void onStep(int index, int total, String action, String target) {
                s.companionStep = index + 1;
                s.companionTotal = total;
                s.companionLabel = action == null ? "" : action;
            }
            public void onDone() {
                s.companionDone = true;
                s.companionDoneTime = System.currentTimeMillis();
            }
            public void exit(boolean completed) { self.exitCompanionMode(completed); }
            public boolean isAborted() { return s.abortTask; }
        };
    }

    /* ---- Kinetic window morph: expanded <-> corner mini (single window) ---- */
    private javax.swing.Timer morphTimer;
    private final Rectangle morphFrom = new Rectangle();
    private final Rectangle morphTo = new Rectangle();
    private long morphT0;
    private boolean morphCollapsing;
    private boolean chromeHidden = false;
    private boolean chromeEnabledState = true;
    private static final long MORPH_MS = 300; // 280-320ms glide at 60 FPS
    private static final int MINI_SIZE = 150;
    private static final int MINI_PAD = 24;

    /** Cubic ease-in-out for natural deceleration into the dock. */
    static double morphEase(double t) {
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        return t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2;
    }

    /** Thread-safe: dispatches the compress animation to the EDT. */
    void animateToMini() {
        SwingUtilities.invokeLater(this::animateToMiniOnEdt);
    }

    /** Thread-safe: dispatches the expand animation to the EDT. */
    void animateToExpanded() {
        SwingUtilities.invokeLater(this::animateToExpandedOnEdt);
    }

    private void animateToMiniOnEdt() {
        try {
            try { companionSavedBounds = getBounds(); } catch (Throwable ignored) {}
            // Floor the frame minimum so the OS honors the 150px collapsed size.
            try { setMinimumSize(new Dimension(MINI_SIZE, MINI_SIZE)); }
            catch (Throwable ignored) {}
            morphFrom.setBounds(getX(), getY(), getWidth(), getHeight());
            try {
                Rectangle max = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getMaximumWindowBounds();
                morphTo.setBounds(max.x + max.width - MINI_SIZE - MINI_PAD,
                                  max.y + max.height - MINI_SIZE - MINI_PAD,
                                  MINI_SIZE, MINI_SIZE);
            } catch (Throwable t) {
                Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
                morphTo.setBounds(scr.width - MINI_SIZE - MINI_PAD,
                                  scr.height - MINI_SIZE - MINI_PAD - 48,
                                  MINI_SIZE, MINI_SIZE);
            }
            morphCollapsing = true;
            morphT0 = System.currentTimeMillis();
            ensureMorphTimer();
        } catch (Throwable ignored) {}
    }

    private void animateToExpandedOnEdt() {
        try {
            // Reveal chrome immediately so it fades back in during the glide.
            setChromeHidden(false);
            setChromeEnabled(true);
            try { setShape(null); } catch (Throwable ignored) {}
            try { setAlwaysOnTop(false); } catch (Throwable ignored) {}
            try { setFocusableWindowState(true); } catch (Throwable ignored) {}
            if (s.morphProgress <= 0.01f) {
                finishExpand();
                return;
            }
            morphFrom.setBounds(getX(), getY(), getWidth(), getHeight());
            Rectangle r = companionSavedBounds != null ? companionSavedBounds : normalBounds;
            if (r != null) morphTo.setBounds(r.x, r.y, r.width, r.height);
            else morphTo.setBounds(morphFrom);
            morphCollapsing = false;
            morphT0 = System.currentTimeMillis();
            ensureMorphTimer();
        } catch (Throwable ignored) {}
    }

    private void ensureMorphTimer() {
        if (morphTimer == null) {
            morphTimer = new javax.swing.Timer(16, e -> morphTick());
            morphTimer.setCoalesce(true);
            morphTimer.start();
        } else {
            morphTimer.restart();
        }
    }

    /** 60 FPS morph tick (EDT). Zero allocation: primitives + reused rects only. */
    private void morphTick() {
        try {
            long now = System.currentTimeMillis();
            double t = (now - morphT0) / (double) MORPH_MS;
            if (t >= 1) t = 1;
            else if (t < 0) t = 0;
            double e = morphEase(t);
            int cx = (int) Math.round(morphFrom.x + (morphTo.x - morphFrom.x) * e);
            int cy = (int) Math.round(morphFrom.y + (morphTo.y - morphFrom.y) * e);
            int cw = (int) Math.round(morphFrom.width + (morphTo.width - morphFrom.width) * e);
            int ch = (int) Math.round(morphFrom.height + (morphTo.height - morphFrom.height) * e);
            setBounds(cx, cy, cw, ch);
            float p = morphCollapsing ? (float) e : (float) (1 - e);
            s.morphProgress = p;
            if (p > 0.85f) setChromeEnabled(false);
            repaint(); // frame-wide repaint drives the chrome cross-fade
            if (t >= 1) {
                morphTimer.stop();
                if (morphCollapsing) finishCollapse();
                else finishExpand();
            }
        } catch (Throwable ignored) {}
    }

    private void finishCollapse() {
        try {
            setBounds(morphTo.x, morphTo.y, morphTo.width, morphTo.height);
            s.morphProgress = 1f;
            chromeHidden = false; // force re-apply (mode may have flipped mid-glide)
            setChromeHidden(true);
            try { setShape(new Ellipse2D.Double(0, 0, MINI_SIZE, MINI_SIZE)); }
            catch (Throwable ignored) {}
            try { setAlwaysOnTop(true); } catch (Throwable ignored) {}
            // Yield OS focus so Robot keystrokes route to the target application.
            try {
                setFocusableWindowState(false);
                KeyboardFocusManager.getCurrentKeyboardFocusManager()
                        .clearGlobalFocusOwner();
            } catch (Throwable ignored) {}
            repaint();
        } catch (Throwable ignored) {}
    }

    private void finishExpand() {
        try {
            Rectangle r = companionSavedBounds != null ? companionSavedBounds : normalBounds;
            if (r != null) setBounds(r.x, r.y, r.width, r.height);
            try { setMinimumSize(new Dimension(780, 500)); } catch (Throwable ignored) {}
            try { setShape(null); } catch (Throwable ignored) {}
            try { setAlwaysOnTop(false); } catch (Throwable ignored) {}
            try { setFocusableWindowState(true); } catch (Throwable ignored) {}
            s.morphProgress = 0f;
            chromeHidden = true; // force re-apply so voice-mode dock stays hidden
            setChromeHidden(false);
            setChromeEnabled(true);
            setExtendedState(Frame.NORMAL);
            toFront();
            try { requestFocus(); } catch (Throwable ignored) {}
            repaint();
        } catch (Throwable ignored) {}
    }

    private void setChromeHidden(boolean hidden) {
        if (chromeHidden == hidden) return;
        chromeHidden = hidden;
        boolean show = !hidden;
        titleBar.setVisible(show);
        rail.setVisible(show);
        topBar.setVisible(show);
        stage.headline.setVisible(show);
        status.setVisible(show);
        dock.setVisible(show && s.mode != AppMode.VOICE);
    }

    private void setChromeEnabled(boolean on) {
        if (chromeEnabledState == on) return;
        chromeEnabledState = on;
        titleBar.setEnabled(on);
        rail.setEnabled(on);
        topBar.setEnabled(on);
        stage.headline.setEnabled(on);
        status.setEnabled(on);
        dock.setEnabled(on);
    }

    /** Called (any thread) after plan parse, before first Step: morph to corner. */
    void enterCompanionMode(int totalSteps) {
        SwingUtilities.invokeLater(this::closeSettings);
        s.abortTask = false;
        s.companionDone = false;
        s.companionMode = true;
        s.companionStep = 0;
        s.companionTotal = totalSteps;
        s.companionLabel = "Starting...";
        setThinking(true);
        animateToMini();
    }

    /** Called when steps finish and PROTON is ready to speak: morph back. */
    void exitCompanionMode(boolean completed) {
        s.companionMode = false;
        if (!completed) s.companionDone = false;
        setThinking(false);
        animateToExpanded();
        if (completed) {
            // Clear the completion pulse shortly after restore so the orb idles.
            javax.swing.Timer clear = new javax.swing.Timer(800, e -> {
                s.companionDone = false;
            });
            clear.setRepeats(false);
            clear.start();
        } else {
            s.companionDone = false;
        }
    }

    /** Mini-orb click / Escape: abort background execution, morph back now. */
    void abortCompanion() {
        s.abortTask = true;
        queryGen++;
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        s.companionMode = false;
        s.companionDone = false;
        setThinking(false);
        animateToExpanded();
    }

    /* ---------- Settings card ---------- */

    void toggleSettings() {
        if (settingsPanel != null && settingsPanel.isVisible()) { closeSettings(); return; }
        if (settingsPanel == null) {
            settingsPanel = new SettingsPanel(Prefs.getBool("wake", false),
                    on -> setWakeEnabled(on), this::closeSettings,
                    NoiseSuppressor.level, lvl -> setNoiseLevel(lvl),
                    () -> {
                        closeSettings();
                        new SetupWindow(true).setVisible(true);
                    });
            getLayeredPane().add(settingsPanel, JLayeredPane.POPUP_LAYER);
        }
        settingsPanel.setWake(Prefs.getBool("wake", false));
        settingsPanel.setNoise(NoiseSuppressor.level);
        IconButton gear = rail.btns[3];
        Point p = SwingUtilities.convertPoint(gear, gear.getWidth() + 14, 0, getLayeredPane());
        Dimension d = settingsPanel.getPreferredSize();
        int maxH = Math.max(300, getLayeredPane().getHeight() - 16);
        int h = Math.min(d.height, maxH);
        int y = Math.max(8, Math.min(p.y, getLayeredPane().getHeight() - h - 8));
        settingsPanel.setBounds(p.x, y, d.width, h);
        settingsPanel.setVisible(true);
        getLayeredPane().repaint();
    }

    /** 0 = off, 1 = normal, 2 = strong; applies instantly to every microphone path and is remembered. */
    void setNoiseLevel(int lvl) {
        lvl = Math.max(0, Math.min(2, lvl));
        NoiseSuppressor.level = lvl;
        Prefs.setInt("noise", lvl);
    }

    void closeSettings() {
        if (settingsPanel != null && settingsPanel.isVisible()) {
            settingsPanel.setVisible(false);
            getLayeredPane().repaint();
        }
        rail.setModeMarker(s.mode == AppMode.VOICE ? 1 : 0);
    }

    /* ---------- Wake word ("Hey Proton") + system tray ---------- */

    private void setWakeEnabled(boolean on) {
        Prefs.setBool("wake", on);
        if (on) {
            startWake();
            s.transcript = "\u201C wake word on -- say Hey Proton \u201D";
        } else {
            stopWake();
            removeTray();
            s.transcript = "\u201C wake word off \u201D";
        }
        s.transcriptTtl = 3.5f;
    }

    private void startWake() {
        ensureTray();
        if (wake == null || !wake.isAlive()) {
            wake = new WakeListener(brain, new WakeListener.Cb() {
                public boolean canListen() {
                    return Prefs.getBool("wake", false) && !s.micActive && !s.speaking
                            && !s.thinking && !s.companionMode && s.mode != AppMode.VOICE
                            && !siriActive;
                }
                public void onWake(String remainder) {
                    SwingUtilities.invokeLater(() -> wakeUp(remainder));
                }
            });
            wake.start();
        }

        // Global "hold W" activation (works while Proton is closed to the tray).
        if (wHotkey == null || !wHotkey.isAlive()) {
            wHotkey = new WHotkey(new WHotkey.Cb() {
                public boolean armed() { return openFromWKeyAllowed(); }
                public void triggered() {
                    SwingUtilities.invokeLater(() -> wakeUp(null));
                }
            });
            wHotkey.start();
        }
    }

    private void stopWake() {
        WakeListener w = wake;
        wake = null;
        if (w != null) w.shutdownListener();
        WHotkey k = wHotkey;
        wHotkey = null;
        if (k != null) k.shutdownHotkey();
    }

    /** The long-press-W shortcut only fires while Proton is in the background. */
    private boolean openFromWKeyAllowed() {
        if (!Prefs.getBool("wake", false)) return false;
        if (siriActive || s.micActive || s.speaking || s.thinking) return false;
        if (s.companionMode) return false;
        try {
            if (isVisible() && (getExtendedState() & Frame.ICONIFIED) == 0) return false;
        } catch (Throwable ignored) {}
        return true;
    }

    /**
     * "Hey Proton" heard: awaken the Siri-style floating overlay instead of
     * opening the main window. The overlay runs its own mic -> STT -> Brain
     * loop so the animation and AI work independently.
     */
    private void wakeUp(String remainder) {
        if (siriActive) return;
        // Take over cleanly from any main-window mic, speech or pending turn.
        queryGen++;
        try { if (wake != null) wake.releaseMic(); } catch (Throwable ignored) {}
        if (s.micActive) cancelMic(null);
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        s.speaking = false;
        s.abortTask = false;
        setThinking(false);
        if (siri == null) siri = new SiriOverlay(this, s, brain);
        siri.activate(remainder);
    }

    /** True while the main window's own ticker is already advancing shared S. */
    boolean isAnimatingForSiri() {
        return !inTray; // tick() only skips its animation work while parked in the tray
    }

    /** The wake overlay finished its dissolve; Proton keeps listening silently. */
    void onSiriFinished() {
        siriActive = false;
        lastNanos = System.nanoTime();
    }

    private void ensureTray() {
        if (trayIcon != null || !SystemTray.isSupported()) return;
        try {
            Image img = new java.awt.image.BaseMultiResolutionImage(
                    BrandLogo.getScaled(16), BrandLogo.getScaled(24),
                    BrandLogo.getScaled(32), BrandLogo.getScaled(48),
                    BrandLogo.getScaled(64));

            PopupMenu menu = new PopupMenu();
            MenuItem open = new MenuItem("Open PROTON");
            open.addActionListener(e -> SwingUtilities.invokeLater(this::showFromTray));
            MenuItem off = new MenuItem("Turn off wake word");
            off.addActionListener(e -> SwingUtilities.invokeLater(() -> {
                setWakeEnabled(false);
                if (settingsPanel != null) settingsPanel.setWake(false);
                showFromTray();
            }));
            MenuItem quit = new MenuItem("Quit");
            quit.addActionListener(e -> SwingUtilities.invokeLater(this::shutdown));
            menu.add(open); menu.add(off); menu.addSeparator(); menu.add(quit);

            TrayIcon ti = new TrayIcon(img, "PROTON AI -- say \"Hey Proton\"", menu);
            ti.setImageAutoSize(true);
            ti.addActionListener(e -> SwingUtilities.invokeLater(this::showFromTray));
            SystemTray.getSystemTray().add(ti);
            trayIcon = ti;
        } catch (Throwable ignored) { trayIcon = null; }
    }

    private void removeTray() {
        TrayIcon ti = trayIcon;
        trayIcon = null;
        if (ti != null) {
            try { SystemTray.getSystemTray().remove(ti); } catch (Throwable ignored) {}
        }
    }

    /** Close button / Escape: with the wake word on, hide to the tray instead of quitting. */
    void closeRequest() {
        if (Prefs.getBool("wake", false) && SystemTray.isSupported()) hideToTray();
        else shutdown();
    }

    private void hideToTray() {
        ensureTray();
        if (trayIcon == null) { shutdown(); return; }
        closeSettings();
        // A live Siri wake conversation owns the mic/speech; just hide the frame.
        if (!siriActive) {
            queryGen++;
            try { brain.stopSpeaking(); } catch (Throwable ignored) {}
            if (s.mode == AppMode.VOICE) setAssistantMode();
            if (s.micActive) cancelMic(null);
            s.speaking = false;
            setThinking(false);
        }
        inTray = true;
        setVisible(false);
    }

    private void showFromTray() {
        inTray = false;
        lastNanos = System.nanoTime();
        try {
            setVisible(true);
            setExtendedState(Frame.NORMAL);
            if (!s.companionMode) {
                setAlwaysOnTop(true);
                toFront();
                requestFocus();
                setAlwaysOnTop(false);
            } else {
                toFront();
            }
        } catch (Throwable ignored) {}
        repaint();
    }

    void shutdown() {
        stopWake();
        removeTray();
        if (ticker != null) ticker.stop();
        if (micThread != null) micThread.stopCapture();
        brain.stopSpeaking();
        try { brain.warmWinTts.shutdown(); } catch (Throwable ignored) {}
        try { brain.disposeIde(); } catch (Throwable ignored) {}
        try { if (companion != null) companion.disposeOverlay(); } catch (Throwable ignored) {}
        try { if (siri != null) siri.disposeOverlay(); } catch (Throwable ignored) {}
        dispose();
        System.exit(0);
    }

    /** Test-only: dock visibility probe (headless-safe, no side effects). */
    boolean getDockVisibleForTest() { return dock.isVisible(); }

    /** Test-only: rail visibility probe (chrome handoff check). */
    boolean getRailVisibleForTest() { return rail.isVisible(); }

    /** Test-only: full teardown without killing the JVM. */
    void shutdownNoExitForTest() {
        if (ticker != null) ticker.stop();
        if (micThread != null) micThread.stopCapture();
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        try { brain.warmWinTts.shutdown(); } catch (Throwable ignored) {}
        try { brain.disposeIde(); } catch (Throwable ignored) {}
        try { if (companion != null) companion.disposeOverlay(); } catch (Throwable ignored) {}
        try { if (siri != null) siri.disposeOverlay(); } catch (Throwable ignored) {}
        dispose();
    }

    void expandComposer()   { s.composerExpanded = true; composer.setExpanded(true); }
    void collapseComposer() {
        s.composerExpanded = false;
        composer.setExpanded(false);
        composer.input.setText("");
        composer.input.transferFocus();
    }

    private float simLevel(double dt) {
        s.simPhase += dt;
        double a = Math.abs(Math.sin(s.simPhase * 2.1));
        double b = Math.abs(Math.sin(s.simPhase * 5.7 + 1.3));
        double c = Math.abs(Math.sin(s.simPhase * 11.3 + 0.7));
        float v = (float) (
            (0.12 + a * 0.30 + b * 0.12 + c * 0.05) *
            (0.62 + Math.random() * 0.38));
        if (v < 0.08f) v = 0.08f;
        if (v > 1f)    v = 1f;
        return v;
    }

    private void tick() {
        long now = System.nanoTime();
        double dt = (now - lastNanos) / 1e9;
        lastNanos = now;
        if (dt > 0.05) dt = 0.05;
        if (dt < 0)    dt = 0.016;
        if (inTray) return; // window hidden in the tray: skip all animation work

        if (s.micActive) {
            float sim = simLevel(dt);
            if (s.micLive) s.targetLevel = Math.max(s.liveLevel, 0.06f + sim * 0.10f);
            else           s.targetLevel = sim;
        } else if (s.speaking) {
            s.targetLevel = simLevel(dt) * 0.95f;
        } else {
            s.targetLevel = 0f;
        }

        float k = s.targetLevel > s.level ? 0.34f : 0.070f;
        s.level += (s.targetLevel - s.level) * k;
        if (s.level < 0.0005f) s.level = 0f;

        float tp = s.thinking ? 1f : 0f;
        float rate = s.thinking ? 1.9f : 2.6f;
        s.thinkPhase += (tp - s.thinkPhase) * Math.min(1f, (float)(dt * rate));
        if (Math.abs(s.thinkPhase - tp) < 0.002f) s.thinkPhase = tp;
        // Companion bot working animation: accelerate orbital runners.
        double workBoost = s.companionMode ? 2.4 : 1.0;
        if (s.thinking) s.thinkTime += dt * (s.companionMode ? 2.5 : 1.0);

        s.noiseT   += dt * workBoost * (0.80 + s.level * 2.6 + s.thinkPhase * 0.45);
        s.rotY     += dt * workBoost * (0.14 + s.level * 0.62) * (1 - s.thinkPhase * 0.72);
        s.ringTime += dt * workBoost;

        float ce = s.composerExpanded ? 1f : 0f;
        s.composerExpand += (ce - s.composerExpand) * Math.min(1f, (float)(dt * 7.5));
        if (Math.abs(s.composerExpand - ce) < 0.002f) s.composerExpand = ce;

        if (s.transcriptTtl > 0f) {
            s.transcriptTtl -= (float) dt;
            if (s.transcriptTtl < 0f) s.transcriptTtl = 0f;
        }
        float tTarget = s.transcriptTtl > 0f ? 1f : 0f;
        s.transcriptAlpha += (tTarget - s.transcriptAlpha) * Math.min(1f, (float)(dt * 4.5));
        float hTarget = 1f - s.transcriptAlpha;
        s.hintAlpha += (hTarget - s.hintAlpha) * Math.min(1f, (float)(dt * 4.5));

        if (composer.mic.active != s.micActive) composer.mic.setActive(s.micActive);
        // Rail markers strictly reflect operating mode (Assistant vs. Voice),
        // never transient mic level -- managed by setAssistantMode/setVoiceMode.
        int wantMarker = (s.mode == AppMode.VOICE) ? 1 : 0;
        if (rail.getModeMarker() != wantMarker) rail.setModeMarker(wantMarker);

        dock.doLayout();
        composer.doLayout();

        orb.repaint();
        status.repaint();
        dock.repaint();

        long hash = (s.thinking ? 1L : 0L) | (s.micActive ? 2L : 0L)
                  | (s.micLive ? 4L : 0L) | (s.speaking ? 8L : 0L)
                  | (s.micHeard ? (1L << 20) : 0L)
                  | (s.companionMode ? (1L << 21) : 0L) | (s.companionDone ? (1L << 22) : 0L)
                  | ((long)(s.composerExpand * 8) << 4);
        if (hash != s.lastStatusHash) {
            s.lastStatusHash = hash;
            rail.repaint();
            topBar.repaint();
            stage.headline.repaint();
        }
    }

    /* ---------- microphone / voice assistant ---------- */

    void toggleMic() {
        if (s.mode == AppMode.VOICE) {
            // Voice Mode owns the mic loop; manual toggles are no-ops.
            if (!s.micActive) startMic();
            return;
        }
        // Assistant Mode: single-turn utterance, no auto-rearm.
        if (s.micActive) stopMic();      // send what has been said right now
        else startMic();
    }

    private void startMic() {
        // barge-in: silence any reply and invalidate pending ones
        queryGen++;
        brain.stopSpeaking();
        Brain.refreshContextAsync();   // foreground window + open apps are ready by the time you finish speaking
        s.speaking = false;
        if (s.thinking) setThinking(false);

        if (!brain.hasGoogle()) {
            s.transcript = "\u201C add a free Google key in Settings for voice input \u201D";
            s.transcriptTtl = 6f;
            return;
        }

        s.micActive = true;
        s.micLive = false;
        s.micHeard = false;
        s.micStart = System.currentTimeMillis();
        s.micLastData = 0L;
        s.liveLevel = 0f;
        s.targetLevel = 0.65f;

        final MicCapture mc = new MicCapture(s, new MicListener() {
            public void onSpeechEnd(MicCapture src) {
                SwingUtilities.invokeLater(() -> { if (micThread == src) stopMic(); });
            }
            public void onNoSpeech(MicCapture src) {
                SwingUtilities.invokeLater(() -> {
                    if (micThread == src) {
                        cancelMic("\u201C I didn't hear anything \u201D");
                        // Voice Mode loops without manual presses; silence re-arms.
                        if (s.mode == AppMode.VOICE) rearmVoiceAfterPause(250, queryGen);
                    }
                });
            }
            public void onFail(MicCapture src) {
                SwingUtilities.invokeLater(() -> {
                    // Hardware failure: surface the message, do not hot-loop a dead mic.
                    if (micThread == src) cancelMic("\u201C microphone unavailable \u201D");
                });
            }
        });
        micThread = mc;
        mc.start();

        composer.mic.setActive(true);
    }

    /**
     * Voice Mode hands-free loop helper. May be called from any background
     * thread: pauses off-EDT, then re-arms the listener on the EDT only if
     * still in Voice Mode for the same generation.
     */
    private void rearmVoiceAfterPause(long pauseMs, int gen) {
        if (s.mode != AppMode.VOICE || !s.continuousVoice) return;
        new Thread(() -> {
            try { Thread.sleep(pauseMs); } catch (InterruptedException ignored) { return; }
            if (gen != queryGen) return;
            if (s.mode != AppMode.VOICE || !s.continuousVoice || s.micActive) return;
            SwingUtilities.invokeLater(() -> {
                if (gen != queryGen) return;
                if (s.mode != AppMode.VOICE || !s.continuousVoice || s.micActive) return;
                startMic();
            });
        }, "voice-rearm").start();
    }

    private void cancelMic(String msg) {
        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        composer.mic.setActive(false);
        MicCapture t = micThread;
        micThread = null;
        if (t != null) t.stopCapture();
        if (msg != null) {
            s.transcript = msg;
            s.transcriptTtl = 3.5f;
        }
    }

    private void stopMic() {
        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        composer.mic.setActive(false);

        final MicCapture t = micThread;
        micThread = null;
        if (t == null) return;

        final int gen = queryGen;

        new Thread(() -> {
            byte[] pcm = t.stopAndGetAudio();
            t.stopCapture();
            if (pcm == null || pcm.length < 6000) {
                SwingUtilities.invokeLater(() -> {
                    if (gen != queryGen) return;
                    s.transcript = "\u201C heard nothing \u201D";
                    s.transcriptTtl = 3f;
                });
                // Assistant single-turn stops here; Voice Mode listens again.
                if (s.mode == AppMode.VOICE) rearmVoiceAfterPause(250, gen);
                return;
            }
            try {
                if (!brain.hasGoogle()) {
                    SwingUtilities.invokeLater(() -> {
                        if (gen != queryGen) return;
                        setThinking(false);
                        s.transcript = "\u201C add a free Google key in Settings for voice input \u201D";
                        s.transcriptTtl = 6f;
                    });
                    return;
                }
                SwingUtilities.invokeLater(() -> { if (gen == queryGen) setThinking(true); });
                String text = brain.transcribe(pcm);
                if (gen != queryGen) return;
                if (text == null || text.trim().length() < 2) {
                    SwingUtilities.invokeLater(() -> {
                        if (gen != queryGen) return;
                        setThinking(false);
                        s.transcript = "\u201C no speech detected \u201D";
                        s.transcriptTtl = 3f;
                    });
                    if (s.mode == AppMode.VOICE) rearmVoiceAfterPause(250, gen);
                    return;
                }
                final String t2 = text.trim();
                SwingUtilities.invokeLater(() -> { if (gen == queryGen) submitQuery(t2); });
            } catch (Throwable ex) {
                SwingUtilities.invokeLater(() -> {
                    if (gen != queryGen) return;
                    s.transcript = "\u201C stt error: " + ex.getMessage() + " \u201D";
                    s.transcriptTtl = 5f;
                    setThinking(false);
                });
                if (s.mode == AppMode.VOICE) rearmVoiceAfterPause(500, gen);
            }
        }, "stt").start();
    }

    void setThinking(boolean on) {
        s.thinking = on;
        if (on) s.thinkTime = 0;
        composer.deep.setActive(on);
        rail.repaint();
        topBar.repaint();
        stage.headline.repaint();
        status.repaint();
    }

    void toggleThinking() { setThinking(!s.thinking); }

    void submitQuery(String text) {
        if (text == null || text.trim().isEmpty()) return;
        final String u = text.trim();
        final int gen = ++queryGen;
        s.transcript = "\u201C" + u + "\u201D";
        s.transcriptTtl = 4.6f;
        setThinking(true);
        Brain.refreshContextAsync();
        brain.earlySpeaker = spoken -> {
            final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                brain.speak(spoken, () -> {
                    if (gen == queryGen && !done.get()) s.speaking = true;
                    SwingUtilities.invokeLater(() -> {
                        if (gen != queryGen || done.get()) return;
                        s.speaking = true;
                        s.transcript = "\u201C" + spoken + "\u201D";
                        s.transcriptTtl = 6.5f;
                    });
                });
            } finally {
                done.set(true);
                s.speaking = false;
            }
        };

        new Thread(() -> {
            try {
                String reply = brain.process(u);
                if (reply == null || reply.trim().isEmpty()) reply = "done.";
                final String r = reply.trim();
                if (gen != queryGen) return;
                // SPEAKING phase: orb/status reflect s.speaking via tick().
                // (If Proton already acknowledged out loud while working, only the follow-up is spoken here.)
                String toSay = brain.remainingSpeech(r);
                if (toSay == null || toSay.trim().isEmpty()) {
                    SwingUtilities.invokeLater(() -> {
                        if (gen != queryGen) return;
                        s.transcript = "\u201C" + r + "\u201D";
                        s.transcriptTtl = 6.5f;
                        setThinking(false);
                    });
                } else {
                    final java.util.concurrent.atomic.AtomicBoolean speechDone = new java.util.concurrent.atomic.AtomicBoolean(false);
                    try {
                        brain.speak(toSay, () -> {
                            if (gen == queryGen && !speechDone.get()) s.speaking = true;
                            SwingUtilities.invokeLater(() -> {
                                if (gen != queryGen) return;
                                if (!speechDone.get()) s.speaking = true;
                                s.transcript = "\u201C" + r + "\u201D";
                                s.transcriptTtl = 6.5f;
                                setThinking(false);
                            });
                        });
                    } finally {
                        speechDone.set(true);
                        s.speaking = false;
                    }
                    if (gen == queryGen) {
                        SwingUtilities.invokeLater(() -> {
                            if (gen != queryGen) return;
                            if (s.thinking) setThinking(false);
                            s.speaking = false;
                        });
                    }
                }
                // Voice Mode hands-free loop only (Assistant mic is single-turn).
                // STANDBY (speaking=false) -> 450ms cooldown -> LISTENING (startMic).
                if (gen == queryGen && s.mode == AppMode.VOICE && s.continuousVoice && !s.micActive) {
                    try { Thread.sleep(450); } catch (InterruptedException ignored) {}
                    if (gen == queryGen && s.mode == AppMode.VOICE && s.continuousVoice && !s.micActive) {
                        SwingUtilities.invokeLater(() -> {
                            if (gen == queryGen && s.mode == AppMode.VOICE
                                    && s.continuousVoice && !s.micActive) startMic();
                        });
                    }
                }
            } catch (Throwable ex) {
                s.speaking = false;
                if (gen != queryGen) return;
                final String m = String.valueOf(ex.getMessage());
                SwingUtilities.invokeLater(() -> {
                    if (gen != queryGen) return;
                    s.transcript = "\u201C error: " + m + " \u201D";
                    s.transcriptTtl = 6f;
                    setThinking(false);
                });
                // Re-arm even after errors so the Voice Mode loop never dies.
                if (gen == queryGen && s.mode == AppMode.VOICE && s.continuousVoice && !s.micActive) {
                    try { Thread.sleep(450); } catch (InterruptedException ignored) {}
                    if (gen == queryGen && s.mode == AppMode.VOICE && s.continuousVoice && !s.micActive) {
                        SwingUtilities.invokeLater(() -> {
                            if (gen == queryGen && s.mode == AppMode.VOICE
                                    && s.continuousVoice && !s.micActive) startMic();
                        });
                    }
                }
            }
        }, "brain").start();
    }
}

/* =============================================================== */
/*  MIC CAPTURE  (records + voice activity detection)              */
/* =============================================================== */

/* =============================================================== */
/*  SETTINGS STORE + WAKE WORD ("Hey Proton")                      */
/* =============================================================== */

final class Prefs {
    private static final File F = new File(System.getProperty("user.home"), ".proton-ai.properties");
    private static final Properties P = new Properties();
    static {
        try (InputStream in = new FileInputStream(F)) { P.load(in); } catch (Throwable ignored) {}
    }
    static synchronized boolean getBool(String k, boolean d) {
        String v = P.getProperty(k);
        return v == null ? d : "true".equalsIgnoreCase(v.trim());
    }
    static synchronized void setBool(String k, boolean v) {
        P.setProperty(k, v ? "true" : "false");
        try (OutputStream o = new FileOutputStream(F)) { P.store(o, "PROTON AI settings"); }
        catch (Throwable ignored) {}
    }
    static synchronized int getInt(String k, int d) {
        String v = P.getProperty(k);
        try { return v == null ? d : Integer.parseInt(v.trim()); } catch (Exception e) { return d; }
    }
    static synchronized void setInt(String k, int v) {
        P.setProperty(k, Integer.toString(v));
        try (OutputStream o = new FileOutputStream(F)) { P.store(o, "PROTON AI settings"); }
        catch (Throwable ignored) {}
    }
    static synchronized String getString(String k, String d) {
        String v = P.getProperty(k);
        return v == null ? d : v;
    }
    static synchronized void setString(String k, String v) {
        if (v == null) P.remove(k); else P.setProperty(k, v);
        try (OutputStream o = new FileOutputStream(F)) { P.store(o, "PROTON AI settings"); }
        catch (Throwable ignored) {}
    }
}

/* =============================================================== */
/*  GITHUB UPDATER -- checks Hellototech/Proton for new commits,    */
/*  installs the newest main.java and recompiles it.                */
/* =============================================================== */

final class UpdateKit {
    static final String OWNER  = "Hellototech";
    static final String REPO   = "Proton";
    static final String BRANCH = "main";
    static final String COMMITS_API = "https://api.github.com/repos/" + OWNER + "/" + REPO + "/commits?per_page=1";
    static final String ZIP_URL     = "https://codeload.github.com/" + OWNER + "/" + REPO + "/zip/refs/heads/" + BRANCH;
    private static final String UA  = "PROTON-AI-Updater/1.0";

    static final int IDLE = 0, CHECKING = 1, AVAILABLE = 2, UP_TO_DATE = 3,
                     INSTALLING = 4, UPDATED = 5, FAILED = 6;

    static volatile int state = IDLE;
    static volatile String message = "Check GitHub for a newer version of PROTON.";
    static volatile boolean auto = Prefs.getBool("update.auto", true);
    private static volatile String latestSha = "";
    private static volatile Runnable repaintHook;
    private static volatile boolean busy = false;
    private static boolean watching = false;
    private static final Object LOCK = new Object();

    private UpdateKit() {}

    static void setRepaintHook(Runnable r) { repaintHook = r; }

    static String buttonLabel() {
        if (state == CHECKING) return "Checking\u2026";
        if (state == INSTALLING) return "Updating\u2026";
        return "Update";
    }

    static Color statusColor() {
        if (state == UP_TO_DATE || state == UPDATED) return new Color(0x3DDC97);
        if (state == AVAILABLE) return new Color(0xC9A0FF);
        if (state == FAILED) return new Color(0xFFB86B);
        if (state == CHECKING || state == INSTALLING) return new Color(0x9A9CB4);
        return Theme.TEXT3;
    }

    static boolean isBusy() {
        return state == CHECKING || state == INSTALLING;
    }

    /** Slider in Settings: on by default, remembered across launches. */
    static void setAuto(boolean on) {
        auto = on;
        Prefs.setBool("update.auto", on);
        if (on) checkAsync(false);
        fire();
    }

    /** The Update button: install a known update, otherwise check GitHub. */
    static void pressUpdate() {
        if (isBusy()) return;
        if (state == UPDATED) return;                 // installed, waiting for restart
        if (state == AVAILABLE && !latestSha.isEmpty()) startInstallAsync(true);
        else checkAsync(true);
    }

    static void checkAsync(final boolean manual) {
        synchronized (LOCK) {
            if (busy) return;
            busy = true;
        }
        Thread t = new Thread(() -> {
            try { runCheck(manual); }
            catch (Throwable ex) { fail(ex); }
            finally { synchronized (LOCK) { busy = false; } }
        }, "proton-update-check");
        t.setDaemon(true);
        t.start();
    }

    private static void runCheck(boolean manual) throws Exception {
        set(CHECKING, "Checking GitHub for new commits\u2026");
        Commit c = fetchLatest();
        String known = Prefs.getString("update.commit", "");
        if (known.isEmpty()) {
            // First ever check: this build is the starting point.
            Prefs.setString("update.commit", c.sha);
            latestSha = c.sha;
            set(UP_TO_DATE, "Up to date.");
            return;
        }
        if (known.equalsIgnoreCase(c.sha)) {
            latestSha = c.sha;
            set(UP_TO_DATE, "Up to date.");
            return;
        }
        latestSha = c.sha;
        if (manual || auto) installBlocking(manual);
        else set(AVAILABLE, "Update available for " + main.APP_NAME);
    }

    private static void startInstallAsync(final boolean restartWhenDone) {
        synchronized (LOCK) {
            if (busy) return;
            busy = true;
        }
        Thread t = new Thread(() -> {
            try { installBlocking(restartWhenDone); }
            catch (Throwable ex) { fail(ex); }
            finally { synchronized (LOCK) { busy = false; } }
        }, "proton-update-install");
        t.setDaemon(true);
        t.start();
    }

    /** Downloads main.java from the latest commit, verifies it compiles, then swaps it in. */
    private static void installBlocking(boolean restartWhenDone) throws Exception {
        String sha = latestSha;
        if (sha.isEmpty()) { set(UP_TO_DATE, "Up to date."); return; }
        File tmp = Files.createTempDirectory("proton-update").toFile();
        try {
            set(INSTALLING, "Downloading update\u2026");
            File src = fetchRemoteSource(tmp);
            File appDir = appDir();
            File classesTarget = classesDir(appDir);
            File target = new File(appDir, "main.java");
            File backup = new File(appDir, "main.java.bak");

            // Compile in an isolated folder first: never touch the app unless the
            // downloaded source builds cleanly.
            set(INSTALLING, "Checking update\u2026");
            File buildDir = new File(tmp, "build");
            compile(src, buildDir);

            set(INSTALLING, "Installing update\u2026");
            if (target.isFile()) copyFile(target, backup);
            try {
                copyFile(src, target);
                // Clear old .class files in app\classes\ when packaged so removed inner classes don't linger
                if (isPackaged() && classesTarget.isDirectory()) {
                    File[] old = classesTarget.listFiles((d, n) -> n.endsWith(".class"));
                    if (old != null) for (File f : old) f.delete();
                }
                copyTree(buildDir, classesTarget);
            } catch (IOException ce) {
                if (backup.isFile()) copyFile(backup, target);
                throw ce;
            }
            Prefs.setString("update.commit", sha);

            if (restartWhenDone) {
                set(UPDATED, "Updated (" + main.APP_VERSION + ") \u00B7 restarting\u2026");
                MemoryToast.show("PROTON updated", "Latest build installed \u00B7 restarting", 0);
                try { Thread.sleep(1600); } catch (InterruptedException ignored) {}
                SwingUtilities.invokeLater(main::restartApp);
            } else {
                set(UPDATED, "Updated (" + main.APP_VERSION + ") \u00B7 restart to finish.");
                MemoryToast.show("PROTON updated", "Latest build installed \u00B7 restart to finish", 0);
            }
        } finally {
            deleteTree(tmp);
        }
    }

    private static Commit fetchLatest() throws IOException {
        String json = httpGet(COMMITS_API);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"sha\"\\s*:\\s*\"([0-9a-fA-F]{40})\"").matcher(json);
        if (!m.find()) throw new IOException("GitHub returned an unexpected answer.");
        Commit c = new Commit();
        c.sha = m.group(1);
        java.util.regex.Matcher mm = java.util.regex.Pattern
                .compile("\"message\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
        if (mm.find()) c.message = unescapeJson(mm.group(1));
        return c;
    }

    private static String httpGet(String url) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setConnectTimeout(12000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            if (code == 403 || code == 429)
                throw new IOException("GitHub is busy \u00B7 try again in a minute.");
            if (code >= 400) throw new IOException("GitHub is unreachable right now.");
            return readAll(c.getInputStream());
        } catch (IllegalArgumentException ex) {
            throw new IOException("GitHub is unreachable right now.");
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void httpDownload(String url, File dest) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setRequestProperty("User-Agent", UA);
            c.setConnectTimeout(12000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("Couldn't download the update.");
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
            }
        } catch (IllegalArgumentException ex) {
            throw new IOException("Couldn't download the update.");
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static File fetchRemoteSource(File tmp) throws IOException {
        File zip = new File(tmp, "proton.zip");
        httpDownload(ZIP_URL, zip);
        File outDir = new File(tmp, "source");
        outDir.mkdirs();
        File out = new File(outDir, "main.java");
        String best = null;
        boolean found = false;
        try (ZipInputStream zin = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName().replace('\\', '/');
                if (!name.endsWith("main.java")) continue;
                if (found && best != null
                        && name.split("/").length > best.split("/").length) continue;
                try (OutputStream o = new FileOutputStream(out)) {
                    byte[] b = new byte[16384];
                    int n;
                    while ((n = zin.read(b)) > 0) o.write(b, 0, n);
                }
                best = name;
                found = true;
            }
        }
        if (!found) throw new IOException("The latest commit has no main.java yet.");
        return out;
    }

    private static void compile(File source, File classesDir) throws IOException {
        if (!classesDir.isDirectory() && !classesDir.mkdirs())
            throw new IOException("Couldn't prepare the update folder.");
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        if (jc != null) {
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int rc;
            try {
                rc = jc.run(null, null, err, "-encoding", "UTF-8", "-d",
                        classesDir.getAbsolutePath(), source.getAbsolutePath());
            } catch (Throwable t) {
                rc = -1;
            }
            if (rc != 0) throw new IOException(compileError(
                    new String(err.toByteArray(), StandardCharsets.UTF_8)));
            return;
        }
        File javac = new File(System.getProperty("java.home", ""),
                "bin" + File.separator + "javac");
        if (!javac.isFile()) {
            javac = new File(System.getProperty("java.home", "") + File.separator + ".."
                    + File.separator + "bin" + File.separator + "javac");
        }
        if (!javac.isFile()) throw new IOException("Java compiler not found on this PC.");
        ProcessBuilder pb = new ProcessBuilder(javac.getAbsolutePath(),
                "-encoding", "UTF-8", "-d", classesDir.getAbsolutePath(), source.getAbsolutePath());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String log = readAll(p.getInputStream());
        try {
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroy();
                throw new IOException("Compiling the update timed out.");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("The update was interrupted.");
        }
        if (p.exitValue() != 0) throw new IOException(compileError(log));
    }

    private static String compileError(String log) {
        String s = log == null ? "" : log.trim();
        if (s.isEmpty()) return "The new version didn't compile.";
        String pick = s;
        for (String line : s.split("\\R")) {
            if (line.contains("error:")) { pick = line.trim(); break; }
        }
        if (pick.length() > 110) pick = pick.substring(0, 107) + "\u2026";
        return "Update failed \u00B7 " + pick;
    }

        private static boolean isPackaged() {
        return "true".equalsIgnoreCase(System.getProperty("proton.packaged"));
        }

    /** Folder that holds the running main.java (app\ when packaged, project folder from source). */
    private static File appDir() {
        String prop = System.getProperty("proton.appdir", "");
        if (!prop.isEmpty()) {
            File d = new File(prop);
            if (d.isDirectory()) return d;
        }
        File cwd = new File(System.getProperty("user.dir", "."));
        if (new File(cwd, "main.java").isFile()) return cwd;
        try {
            File f = new File(UpdateKit.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            if (f.isDirectory()) {
                if ("classes".equals(f.getName()) && f.getParentFile() != null
                        && new File(f.getParentFile(), "main.java").isFile()) {
                    return f.getParentFile();
                }
                return f;
            }
            if (f.isFile() && f.getParentFile() != null) return f.getParentFile();
        } catch (Throwable ignored) {}
        return cwd;
    }

    /** Where compiled .class files live: app\classes\ when packaged, appDir\ from source. */
    private static File classesDir(File appDir) {
        if (isPackaged()) {
            File cls = new File(appDir, "classes");
            if (!cls.isDirectory()) cls.mkdirs();
            return cls;
        }
        return appDir;
    }

    private static void copyFile(File from, File to) throws IOException {
        Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void copyTree(File from, File to) throws IOException {
        File[] kids = from.listFiles();
        if (kids == null) return;
        if (!to.isDirectory() && !to.mkdirs()) throw new IOException("Couldn't write the update.");
        for (File k : kids) {
            File dst = new File(to, k.getName());
            if (k.isDirectory()) copyTree(k, dst);
            else if (k.getName().endsWith(".class")) copyFile(k, dst);
        }
    }

    private static void deleteTree(File f) {
        try {
            if (f == null || !f.exists()) return;
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
            f.delete();
        } catch (Throwable ignored) {}
    }

    private static String shortSha(String sha) {
        return sha == null ? "" : (sha.length() > 7 ? sha.substring(0, 7) : sha);
    }

    private static String unescapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\n", " ").replace("\\t", " ")
                .replace("\\\"", "\"").replace("\\/", "/").replace("\\\\", "\\");
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = i.read(b)) > 0) out.write(b, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void set(int st, String msg) {
        state = st;
        message = msg == null ? "" : msg;
        fire();
    }

    private static void fire() {
        Runnable r = repaintHook;
        if (r != null) {
            try { SwingUtilities.invokeLater(r); } catch (Throwable ignored) {}
        }
    }

    private static void fail(Throwable t) {
        String m = t == null ? "" : String.valueOf(t.getMessage());
        if (m == null || m.trim().isEmpty() || "null".equals(m))
            m = "Couldn't check GitHub for updates.";
        set(FAILED, m);
    }

    /** Background auto-update watcher; does nothing while the slider is off. */
    static void startAutoWatch() {
        synchronized (LOCK) {
            if (watching) return;
            watching = true;
        }
        Thread t = new Thread(() -> {
            try { Thread.sleep(8000); } catch (InterruptedException e) { return; }
            while (true) {
                try { if (auto) checkAsync(false); } catch (Throwable ignored) {}
                try { Thread.sleep(10L * 60L * 1000L); } catch (InterruptedException e) { return; }
            }
        }, "proton-update-watch");
        t.setDaemon(true);
        t.start();
    }

    private static final class Commit {
        String sha = "";
        String message = "";
    }
}

final class WakeWord {
    private static final Set<String> GREET = new HashSet<>(Arrays.asList(
        "hey", "hay", "hi", "hello", "okay", "ok", "yo", "hei", "heya", "a", "eh"));
    private static final Set<String> NAMES = new HashSet<>(Arrays.asList(
        "proton", "protons", "proton's", "protein", "protean", "protoin", "protan",
        "protun", "prouton", "protone", "brotan"));

    private static int lev(String a, String b) {
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int c = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + c);
            }
            int[] t = prev; prev = cur; cur = t;
        }
        return prev[b.length()];
    }
    private static boolean near(String w) {
        return NAMES.contains(w) || lev(w, "proton") <= 1;
    }

    /** Returns the words spoken AFTER "hey proton" (possibly ""), or null if no wake phrase. */
    static String match(String text) {
        if (text == null) return null;
        String t = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9' ]", " ")
                       .replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) return null;
        String[] w = t.split(" ");
        int lim = Math.min(w.length, 3);
        for (int i = 0; i < lim; i++) {
            if (!GREET.contains(w[i]) || i + 1 >= w.length) continue;
            int used = 0;
            if (near(w[i + 1])) used = 2;
            else if (w[i + 1].equals("pro") && i + 2 < w.length && w[i + 2].equals("ton")) used = 3;
            if (used == 0) continue;
            int from = i + used;
            StringBuilder b = new StringBuilder();
            for (int k = from; k < w.length; k++) { if (b.length() > 0) b.append(' '); b.append(w[k]); }
            return b.toString();
        }
        // bare "proton" / "proton?" on its own
        if (w.length <= 2 && near(w[0])) {
            StringBuilder b = new StringBuilder();
            for (int k = 1; k < w.length; k++) { if (b.length() > 0) b.append(' '); b.append(w[k]); }
            return b.toString();
        }
        return null;
    }
}

/* =============================================================== */
/*  NOISE CANCELLATION -- real-time mic denoiser (pure Java)       */
/* =============================================================== */

/**
 * Streaming noise suppressor for the microphone: 90 Hz high-pass (rumble / AC hum), then an STFT
 * Wiener filter (decision-directed a-priori SNR, per-bin noise tracking, frequency + time smoothing).
 * It removes steady background noise: fans, air-conditioning, hiss, traffic hum, keyboard-room noise.
 * Adds ~32 ms of delay and keeps the sample count identical (in place).
 */
final class NoiseSuppressor {
    /** 0 = off, 1 = normal, 2 = strong. Shared by every microphone path. */
    static volatile int level = 1;
    static { try { level = Math.max(0, Math.min(2, Prefs.getInt("noise", 1))); } catch (Throwable ignored) {} }

    /** Strong mode also asks for a little more energy before a sound counts as speech. */
    static double vadBoost() { return level >= 2 ? 1.6 : 1.0; }

    private final int N, H, BINS;
    private final float[] win, cosT, sinT;
    private final int[] rev;
    private final float[] re, im, noise, prevClean, gain, tmpGain;
    // minimum-statistics noise tracking (smoothed periodogram, sliding minimum over ~3 s)
    private static final int SUBS = 8, SUBLEN = 24;
    private static final float BIAS = 1.9f;
    private final float[] ps, curMin, initAvg;
    private final float[][] subMin;
    private int subCount = 0, subIdx = 0;
    private float[] inBuf;
    private int inLen = 0;
    private final float[] olap;
    private float[] fifo;
    private int fHead = 0, fLen = 0;
    private int frames = 0;
    private static final int INIT_FRAMES = 10;
    // high-pass biquad (direct form I)
    private final float b0, b1, b2, a1, a2;
    private float x1, x2, y1, y2;

    NoiseSuppressor(float sampleRate) {
        N = sampleRate >= 32000f ? 1024 : 512;
        H = N / 2;
        BINS = N / 2 + 1;
        win = new float[N];
        for (int i = 0; i < N; i++) win[i] = (float) Math.sqrt(0.5 - 0.5 * Math.cos(2 * Math.PI * i / N));   // sqrt-Hann
        cosT = new float[N / 2]; sinT = new float[N / 2];
        for (int k = 0; k < N / 2; k++) { cosT[k] = (float) Math.cos(2 * Math.PI * k / N); sinT[k] = (float) Math.sin(2 * Math.PI * k / N); }
        rev = new int[N];
        int bits = Integer.numberOfTrailingZeros(N);
        for (int i = 0; i < N; i++) rev[i] = Integer.reverse(i) >>> (32 - bits);
        re = new float[N]; im = new float[N];
        noise = new float[BINS]; prevClean = new float[BINS]; gain = new float[BINS]; tmpGain = new float[BINS];
        ps = new float[BINS]; curMin = new float[BINS]; initAvg = new float[BINS];
        subMin = new float[SUBS][BINS];
        inBuf = new float[N + 8192];
        olap = new float[N];
        fifo = new float[N * 4 + 8192];
        fLen = N;   // constant N-sample delay: output length always equals input length
        double w0 = 2 * Math.PI * 90.0 / sampleRate, cs = Math.cos(w0), al = Math.sin(w0) / (2 * 0.7071);
        double a0 = 1 + al;
        b0 = (float) ((1 + cs) / 2 / a0); b1 = (float) (-(1 + cs) / a0); b2 = b0;
        a1 = (float) (-2 * cs / a0); a2 = (float) ((1 - al) / a0);
    }

    /** Cleans 16-bit little-endian mono PCM in place. */
    void processInPlace(byte[] buf, int nBytes) {
        int ns = nBytes / 2;
        if (inLen + ns > inBuf.length) inBuf = java.util.Arrays.copyOf(inBuf, inLen + ns + 4096);
        for (int i = 0; i < ns; i++) {
            short v = (short) ((buf[i * 2 + 1] << 8) | (buf[i * 2] & 0xFF));
            float x = v / 32768f;
            float y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y;
            inBuf[inLen++] = y;
        }
        while (inLen >= N) {
            frame();
            System.arraycopy(inBuf, H, inBuf, 0, inLen - H);
            inLen -= H;
        }
        for (int i = 0; i < ns; i++) {
            float y = fLen > 0 ? fifo[fHead++] : 0f;
            if (fLen > 0) fLen--;
            if (y > 1f) y = 1f; else if (y < -1f) y = -1f;
            int o = Math.round(y * 32767f);
            buf[i * 2] = (byte) (o & 0xFF);
            buf[i * 2 + 1] = (byte) ((o >> 8) & 0xFF);
        }
        if (fLen == 0) fHead = 0;
    }

    private void frame() {
        final int lvl = level;
        final float floor = lvl >= 2 ? 0.05f : 0.18f;
        final float over  = lvl >= 2 ? 1.8f  : 1.3f;
        final float alpha = lvl >= 2 ? 0.94f : 0.90f;

        for (int i = 0; i < N; i++) { re[i] = inBuf[i] * win[i]; im[i] = 0f; }
        fft(false);

        boolean init = frames < INIT_FRAMES;
        for (int k = 0; k < BINS; k++) {
            float p = re[k] * re[k] + im[k] * im[k];
            float nz;
            if (init) {
                initAvg[k] = (initAvg[k] * frames + p) / (frames + 1);
                ps[k] = initAvg[k];
                nz = initAvg[k];
                noise[k] = nz;
            } else {
                if (frames == INIT_FRAMES) {                       // hand over from the start-up average
                    curMin[k] = initAvg[k] / BIAS;
                    for (int u = 0; u < SUBS; u++) subMin[u][k] = initAvg[k] / BIAS;
                }
                ps[k] = 0.88f * ps[k] + 0.12f * p;
                if (ps[k] < curMin[k]) curMin[k] = ps[k];
                float m = curMin[k];
                for (int u = 0; u < SUBS; u++) if (subMin[u][k] < m) m = subMin[u][k];
                nz = BIAS * m;
                noise[k] = nz;
            }
            float nn = nz * over + 1e-12f;
            float gamma = p / nn;
            float xi = alpha * (prevClean[k] / nn) + (1f - alpha) * Math.max(gamma - 1f, 0f);
            float g = xi / (1f + xi);
            gain[k] = init ? floor : Math.max(g, floor);
        }
        if (!init && ++subCount >= SUBLEN) {                        // close a sub-window
            subCount = 0;
            for (int k = 0; k < BINS; k++) { subMin[subIdx][k] = curMin[k]; curMin[k] = ps[k]; }
            subIdx = (subIdx + 1) % SUBS;
        }
        frames++;
        // smooth across frequency (kills "musical noise" speckles)
        tmpGain[0] = gain[0]; tmpGain[BINS - 1] = gain[BINS - 1];
        for (int k = 1; k < BINS - 1; k++) tmpGain[k] = 0.25f * gain[k - 1] + 0.5f * gain[k] + 0.25f * gain[k + 1];
        for (int k = 0; k < BINS; k++) {
            float g = tmpGain[k];
            float p = re[k] * re[k] + im[k] * im[k];
            prevClean[k] = g * g * p;
            re[k] *= g; im[k] *= g;
            if (k > 0 && k < N / 2) { re[N - k] *= g; im[N - k] *= g; }
        }
        fft(true);
        for (int i = 0; i < N; i++) olap[i] += re[i] * win[i];
        // first H samples are complete
        if (fHead + fLen + H > fifo.length) {
            if (fHead > 0) { System.arraycopy(fifo, fHead, fifo, 0, fLen); fHead = 0; }
            if (fLen + H > fifo.length) fifo = java.util.Arrays.copyOf(fifo, fLen + H + 8192);
        }
        System.arraycopy(olap, 0, fifo, fHead + fLen, H);
        fLen += H;
        System.arraycopy(olap, H, olap, 0, N - H);
        java.util.Arrays.fill(olap, N - H, N, 0f);
    }

    private void fft(boolean inverse) {
        final int n = N;
        for (int i = 0; i < n; i++) {
            int j = rev[i];
            if (j > i) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
        }
        for (int len = 2; len <= n; len <<= 1) {
            int half = len >> 1, step = n / len;
            for (int i = 0; i < n; i += len) {
                for (int j = 0; j < half; j++) {
                    float wr = cosT[j * step], wi = inverse ? sinT[j * step] : -sinT[j * step];
                    int a = i + j, b = a + half;
                    float tr = re[b] * wr - im[b] * wi, ti = re[b] * wi + im[b] * wr;
                    re[b] = re[a] - tr; im[b] = im[a] - ti;
                    re[a] += tr; im[a] += ti;
                }
            }
        }
        if (inverse) { float s = 1f / n; for (int i = 0; i < n; i++) { re[i] *= s; im[i] *= s; } }
    }
}

/** Always-on, low-footprint wake listener: VAD-gated short clips -> STT -> "hey proton". */
class WakeListener extends Thread {
    interface Cb {
        boolean canListen();            // false while the main mic / speech / task owns audio
        void onWake(String remainder);  // called off-EDT
    }
    private final Brain brain;
    private final Cb cb;
    private volatile boolean alive = true;
    private volatile TargetDataLine line;
    private volatile float sr = 16000f;
    private volatile NoiseSuppressor ns;

    WakeListener(Brain b, Cb c) {
        brain = b; cb = c;
        setDaemon(true);
        setName("proton-wake");
    }

    void shutdownListener() {
        alive = false;
        closeLine();
        interrupt();
    }

    private void closeLine() {
        TargetDataLine l = line;
        line = null;
        if (l != null) {
            try { l.stop(); } catch (Exception ignored) {}
            try { l.close(); } catch (Exception ignored) {}
        }
    }

    /** Free the microphone immediately (e.g. a global hotkey just woke Siri). */
    void releaseMic() { closeLine(); }

    private boolean openLine() {
        try {
            AudioFormat fmt = new AudioFormat(16000f, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
            if (!AudioSystem.isLineSupported(info)) {
                fmt = new AudioFormat(44100f, 16, 1, true, false);
                info = new DataLine.Info(TargetDataLine.class, fmt);
            }
            if (!AudioSystem.isLineSupported(info)) return false;
            TargetDataLine l = (TargetDataLine) AudioSystem.getLine(info);
            l.open(fmt, 8192);
            l.start();
            sr = fmt.getSampleRate();
            ns = new NoiseSuppressor(sr);
            line = l;
            return true;
        } catch (Throwable t) { return false; }
    }

    public void run() {
        byte[] buf = new byte[2048];
        ArrayDeque<byte[]> pre = new ArrayDeque<>();
        ByteArrayOutputStream seg = new ByteArrayOutputStream();
        boolean inSpeech = false;
        double noise = 0.006, loudMs = 0, quietMs = 0, segMs = 0;
        while (alive) {
            try {
                if (!brain.hasGoogle() || !cb.canListen()) {
                    if (line != null) closeLine();
                    inSpeech = false; loudMs = 0; quietMs = 0; segMs = 0;
                    pre.clear(); seg.reset();
                    Thread.sleep(300);
                    continue;
                }
                TargetDataLine l = line;
                if (l == null) {
                    if (!openLine()) { Thread.sleep(3000); continue; }
                    l = line;
                    if (l == null) continue;
                }
                int n = l.read(buf, 0, buf.length);
                if (n <= 0) continue;
                NoiseSuppressor nsp = ns;
                if (NoiseSuppressor.level > 0 && nsp != null) nsp.processInPlace(buf, n & ~1);   // noise cancellation
                double sum = 0;
                int count = n / 2;
                for (int i = 0; i < count; i++) {
                    short v = (short) ((buf[i * 2 + 1] << 8) | (buf[i * 2] & 0xFF));
                    double f = v / 32768.0;
                    sum += f * f;
                }
                double rms = Math.sqrt(sum / Math.max(1, count));
                double chunkMs = n * 1000.0 / (sr * 2);
                double thr = Math.max(0.015, Math.min(0.06, noise * 3.0)) * NoiseSuppressor.vadBoost();

                if (!inSpeech) {
                    pre.addLast(Arrays.copyOf(buf, n));
                    while (pre.size() > 8) pre.removeFirst();
                    if (rms > thr) {
                        loudMs += chunkMs;
                        if (loudMs >= 120) {
                            inSpeech = true;
                            seg.reset();
                            for (byte[] c : pre) seg.write(c, 0, c.length);
                            segMs = 0; quietMs = 0;
                        }
                    } else {
                        loudMs = 0;
                        noise = Math.min(0.02, noise * 0.95 + rms * 0.05);
                    }
                } else {
                    seg.write(buf, 0, n);
                    segMs += chunkMs;
                    if (rms > thr * 0.7) quietMs = 0; else quietMs += chunkMs;
                    if (quietMs > 700 || segMs > 5000) {
                        inSpeech = false; loudMs = 0; pre.clear();
                        byte[] pcm = seg.toByteArray();
                        seg.reset();
                        double voiced = segMs - quietMs;
                        segMs = 0; quietMs = 0;
                        if (voiced >= 350 && cb.canListen()) {
                            String text = null;
                            try { text = brain.transcribeWake(Brain.toWav(pcm, (int) sr)); }
                            catch (Throwable ignored) {}
                            try { l.flush(); } catch (Throwable ignored) {}
                            String rem = WakeWord.match(text);
                            if (rem != null) {
                                closeLine();          // free the mic for the main listener
                                cb.onWake(rem);
                                Thread.sleep(2500);   // let the UI take over before re-arming
                            }
                        }
                    }
                }
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                closeLine();
                try { Thread.sleep(2000); } catch (InterruptedException ie) { break; }
            }
        }
        closeLine();
    }
}

/**
 * Global "hold W" activation. AWT cannot see keys while another app has focus,
 * so a small warm PowerShell helper polls GetAsyncKeyState. The helper stays
 * alive while the wake feature is on; the reader only fires when Proton is in
 * the background (tray/minimised) and idle.
 */
final class WHotkey extends Thread {

    interface Cb {
        boolean armed();
        void triggered();
    }

    private static final long HOLD_MS = 800L;

    private final Cb cb;
    private volatile boolean alive = true;
    private volatile Process proc;
    private volatile Thread reader;

    WHotkey(Cb cb) {
        this.cb = cb;
        setDaemon(true);
        setName("proton-whotkey");
    }

    void shutdownHotkey() {
        alive = false;
        killProc();
        interrupt();
    }

    private void killProc() {
        Process p = proc;
        proc = null;
        if (p != null) { try { p.destroy(); } catch (Throwable ignored) {} }
        Thread r = reader;
        reader = null;
        if (r != null && r != Thread.currentThread()) {
            try { r.join(300); } catch (InterruptedException ignored) {}
        }
    }

    public void run() {
        while (alive) {
            try {
                Process p = proc;
                if (p != null && !p.isAlive()) killProc();
                if (proc == null) startHelper();
                Thread.sleep(1000);
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                killProc();
                try { Thread.sleep(1500); } catch (InterruptedException ie) { break; }
            }
        }
        killProc();
    }

    private void startHelper() {
        try {
            String enc = Base64.getEncoder().encodeToString(
                    script().getBytes(StandardCharsets.UTF_16LE));
            ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile",
                    "-NonInteractive", "-WindowStyle", "Hidden",
                    "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc);
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            proc = p;
            Thread r = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while (alive && proc == p && (line = br.readLine()) != null) {
                        if (line.trim().equals("WAKE") && cb.armed()) cb.triggered();
                    }
                } catch (Throwable ignored) {}
            }, "proton-whotkey-reader");
            r.setDaemon(true);
            reader = r;
            r.start();
        } catch (Throwable t) {
            killProc();
        }
    }

    private static String script() {
        return "$ErrorActionPreference='SilentlyContinue'\n"
            + "Add-Type -TypeDefinition 'using System; using System.Runtime.InteropServices; "
            + "public class ProtonWKey { [DllImport(\"user32.dll\")] public static extern short "
            + "GetAsyncKeyState(int vKey); }'\n"
            + "$parentPid = " + ProcessHandle.current().pid() + "\n"
            + "$tick = 0\n"
            + "$down = ([ProtonWKey]::GetAsyncKeyState(0x57) -band 0x8000) -ne 0\n"
            + "$held = 0\n"
            + "$latched = $down\n"
            + "while ($true) {\n"
            + "  $down = ([ProtonWKey]::GetAsyncKeyState(0x57) -band 0x8000) -ne 0\n"
            + "  if ($down) {\n"
            + "    if (-not $latched) {\n"
            + "      $held += 200\n"
            + "      if ($held -ge " + HOLD_MS + ") {\n"
            + "        [Console]::Out.WriteLine('WAKE')\n"
            + "        [Console]::Out.Flush()\n"
            + "        $latched = $true\n"
            + "      }\n"
            + "    }\n"
            + "  } else {\n"
            + "    $held = 0\n"
            + "    $latched = $false\n"
            + "  }\n"
            + "  $tick++\n"
            + "  if ($tick -ge 25) {\n"
            + "    $tick = 0\n"
            + "    try { [void][System.Diagnostics.Process]::GetProcessById($parentPid) } catch { break }\n"
            + "  }\n"
            + "  Start-Sleep -Milliseconds 200\n"
            + "}\n";
    }
}

/**
 * Warm persistent Windows SAPI TTS worker (hidden PowerShell + System.Speech).
 * Eliminates cold powershell.exe startup latency on local TTS fallback and
 * supports instant SpeakAsyncCancelAll() barge-in.
 */
final class WarmWinTts {
    private volatile boolean alive = true;
    private volatile Process proc;
    private volatile BufferedWriter stdinWriter;
    private volatile Thread reader;

    private final Object procLock = new Object();
    private final Object speechLock = new Object();
    private final Object waitLock = new Object();

    private volatile boolean startedSignal = false;
    private volatile boolean doneSignal = false;
    private volatile boolean cancelled = false;

    void warmUpAsync() {
        if (!Brain.isWin() || !alive) return;
        Thread t = new Thread(this::ensureStarted, "proton-win-tts-warm");
        t.setDaemon(true);
        t.start();
    }

    boolean speak(String text, Runnable onAudioStart) {
        if (!Brain.isWin() || !alive || text == null || text.trim().isEmpty()) return false;
        synchronized (speechLock) {
            if (!alive) return false;
            if (!ensureStarted()) return false;
            synchronized (waitLock) {
                cancelled = false;
                startedSignal = false;
                doneSignal = false;
            }
            String b64 = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
            if (!sendLine("SAY:" + b64)) {
                killProc();
                if (!ensureStarted() || !sendLine("SAY:" + b64)) return false;
            }

            long startDeadline = System.currentTimeMillis() + 10000L;
            synchronized (waitLock) {
                while (!startedSignal && !doneSignal && !cancelled && alive) {
                    Process p = proc;
                    if (p == null || !p.isAlive()) break;
                    long rem = startDeadline - System.currentTimeMillis();
                    if (rem <= 0) break;
                    try { waitLock.wait(Math.min(100L, rem)); }
                    catch (InterruptedException ie) { cancelled = true; break; }
                }
            }
            if (cancelled || !alive) return true;
            if (onAudioStart != null) {
                try { onAudioStart.run(); } catch (Throwable ignored) {}
            }
            long doneDeadline = System.currentTimeMillis() + 120000L;
            synchronized (waitLock) {
                while (!doneSignal && !cancelled && alive) {
                    Process p = proc;
                    if (p == null || !p.isAlive()) break;
                    long rem = doneDeadline - System.currentTimeMillis();
                    if (rem <= 0) break;
                    try { waitLock.wait(Math.min(200L, rem)); }
                    catch (InterruptedException ie) { cancelled = true; break; }
                }
            }
            return startedSignal || doneSignal || cancelled;
        }
    }

    void stop() {
        synchronized (waitLock) {
            cancelled = true;
            waitLock.notifyAll();
        }
        sendLine("STOP");
    }

    void shutdown() {
        alive = false;
        synchronized (waitLock) {
            cancelled = true;
            waitLock.notifyAll();
        }
        sendLine("EXIT");
        Process p = proc;
        if (p != null) {
            try { p.waitFor(300, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        }
        killProc();
    }

    private boolean ensureStarted() {
        synchronized (procLock) {
            if (!alive) return false;
            Process cur = proc;
            if (cur != null && cur.isAlive() && stdinWriter != null) return true;
            killProc();
            try {
                String enc = Base64.getEncoder().encodeToString(
                        script().getBytes(StandardCharsets.UTF_16LE));
                ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile",
                        "-NonInteractive", "-WindowStyle", "Hidden",
                        "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc);
                pb.redirectErrorStream(true);
                final Process p = pb.start();
                final BufferedWriter bw = new BufferedWriter(
                        new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
                proc = p;
                stdinWriter = bw;
                Thread r = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while (alive && proc == p && (line = br.readLine()) != null) {
                            String cmd = line.trim();
                            if ("START".equals(cmd)) {
                                synchronized (waitLock) {
                                    startedSignal = true;
                                    waitLock.notifyAll();
                                }
                            } else if ("DONE".equals(cmd)) {
                                synchronized (waitLock) {
                                    doneSignal = true;
                                    waitLock.notifyAll();
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        synchronized (waitLock) {
                            if (proc == p) proc = null;
                            waitLock.notifyAll();
                        }
                    }
                }, "proton-win-tts-reader");
                r.setDaemon(true);
                reader = r;
                r.start();
                return true;
            } catch (Throwable t) {
                killProc();
                return false;
            }
        }
    }

    private boolean sendLine(String cmd) {
        BufferedWriter bw = stdinWriter;
        Process p = proc;
        if (bw == null || p == null || !p.isAlive()) return false;
        try {
            synchronized (bw) {
                bw.write(cmd);
                bw.newLine();
                bw.flush();
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void killProc() {
        BufferedWriter bw = stdinWriter;
        stdinWriter = null;
        if (bw != null) { try { bw.close(); } catch (Throwable ignored) {} }
        Process p = proc;
        proc = null;
        if (p != null) { try { p.destroy(); } catch (Throwable ignored) {} }
        Thread r = reader;
        reader = null;
        if (r != null && r != Thread.currentThread()) {
            try { r.join(250); } catch (InterruptedException ignored) {}
        }
    }

    private static String script() {
        return "$ErrorActionPreference='SilentlyContinue'\n"
            + "Add-Type -AssemblyName System.Speech\n"
            + "Add-Type -ReferencedAssemblies System.Speech -TypeDefinition @\"\n"
            + "using System;\n"
            + "using System.Speech.Synthesis;\n"
            + "using System.Text;\n"
            + "public class ProtonWinTts {\n"
            + "    public static void Run() {\n"
            + "        Console.InputEncoding = Encoding.UTF8;\n"
            + "        Console.OutputEncoding = Encoding.UTF8;\n"
            + "        using (var synth = new SpeechSynthesizer()) {\n"
            + "            try { synth.SelectVoiceByHints(VoiceGender.Male, VoiceAge.Adult); } catch {}\n"
            + "            synth.Volume = 100;\n"
            + "            synth.Rate = 1;\n"
            + "            var stateLock = new object();\n"
            + "            var outLock = new object();\n"
            + "            Prompt currentPrompt = null;\n"
            + "            Prompt cancelledPrompt = null;\n"
            + "            synth.SpeakCompleted += (s, e) => {\n"
            + "                lock (stateLock) {\n"
            + "                    if (e.Prompt == cancelledPrompt) return;\n"
            + "                    if (e.Prompt == currentPrompt) currentPrompt = null;\n"
            + "                }\n"
            + "                lock (outLock) {\n"
            + "                    Console.WriteLine(\"DONE\");\n"
            + "                    Console.Out.Flush();\n"
            + "                }\n"
            + "            };\n"
            + "            string line;\n"
            + "            while ((line = Console.In.ReadLine()) != null) {\n"
            + "                if (line.StartsWith(\"SAY:\")) {\n"
            + "                    lock (stateLock) {\n"
            + "                        cancelledPrompt = currentPrompt;\n"
            + "                        currentPrompt = null;\n"
            + "                    }\n"
            + "                    synth.SpeakAsyncCancelAll();\n"
            + "                    string text = Encoding.UTF8.GetString(Convert.FromBase64String(line.Substring(4)));\n"
            + "                    lock (outLock) {\n"
            + "                        Console.WriteLine(\"START\");\n"
            + "                        Console.Out.Flush();\n"
            + "                    }\n"
            + "                    lock (stateLock) {\n"
            + "                        currentPrompt = synth.SpeakAsync(text);\n"
            + "                    }\n"
            + "                } else if (line == \"STOP\") {\n"
            + "                    synth.SpeakAsyncCancelAll();\n"
            + "                } else if (line == \"EXIT\") {\n"
            + "                    lock (stateLock) {\n"
            + "                        cancelledPrompt = currentPrompt;\n"
            + "                        currentPrompt = null;\n"
            + "                    }\n"
            + "                    synth.SpeakAsyncCancelAll();\n"
            + "                    break;\n"
            + "                }\n"
            + "            }\n"
            + "        }\n"
            + "    }\n"
            + "}\n"
            + "\"@\n"
            + "[ProtonWinTts]::Run()\n";
    }
}

/** Frosted obsidian liquid-glass settings overlay opened by the rail's gear icon. */
@SuppressWarnings("serial")
class SettingsPanel extends JComponent {
    private static final int PANEL_W = 396;
    private static final int CONTENT_H = 568;

    private final Runnable onClose;
    private final java.util.function.Consumer<Boolean> onWake;
    private final java.util.function.Consumer<Integer> onNoise;
    private final Runnable onChangeKeys;
    private boolean wakeOn;
    private int noiseLevel;
    private float wakeAnim;
    private float autoAnim;
    private javax.swing.Timer toggleTimer;
    private int scrollY = 0;

    private boolean hoverClose = false, hoverChange = false, hoverUpdate = false;
    private boolean hoverWake = false, hoverAuto = false;
    private int hoverSeg = -1;

    private final Rectangle toggleR = new Rectangle();
    private final Rectangle wakeRowR = new Rectangle();
    private final Rectangle closeR = new Rectangle();
    private final Rectangle keysR = new Rectangle();
    private final Rectangle updateR = new Rectangle();
    private final Rectangle autoR = new Rectangle();
    private final Rectangle autoRowR = new Rectangle();
    private final Rectangle[] segR = {new Rectangle(), new Rectangle(), new Rectangle()};

    SettingsPanel(boolean wakeOn, java.util.function.Consumer<Boolean> onWake, Runnable onClose,
                  int noiseLevel, java.util.function.Consumer<Integer> onNoise,
                  Runnable onChangeKeys) {
        this.wakeOn = wakeOn;
        this.onWake = onWake;
        this.onClose = onClose;
        this.noiseLevel = noiseLevel;
        this.onNoise = onNoise;
        this.onChangeKeys = onChangeKeys;
        this.wakeAnim = wakeOn ? 1f : 0f;
        this.autoAnim = UpdateKit.auto ? 1f : 0f;
        setOpaque(false);
        setPreferredSize(new Dimension(PANEL_W, CONTENT_H));
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        UpdateKit.setRepaintHook(this::repaint);

        toggleTimer = new javax.swing.Timer(16, e -> {
            float wt = SettingsPanel.this.wakeOn ? 1f : 0f;
            float at = UpdateKit.auto ? 1f : 0f;
            wakeAnim += (wt - wakeAnim) * 0.28f;
            autoAnim += (at - autoAnim) * 0.28f;
            boolean doneW = Math.abs(wt - wakeAnim) < 0.01f;
            boolean doneA = Math.abs(at - autoAnim) < 0.01f;
            if (doneW) wakeAnim = wt;
            if (doneA) autoAnim = at;
            repaint();
            if (doneW && doneA) toggleTimer.stop();
        });
        toggleTimer.setCoalesce(true);

        addMouseListener(new MouseAdapter() {
            public void mousePressed(MouseEvent e) {
                Point p = e.getPoint();
                if (closeR.contains(p)) { SettingsPanel.this.onClose.run(); return; }
                if (p.y < 58) return;
                if (keysR.contains(p)) { SettingsPanel.this.onChangeKeys.run(); return; }
                if (updateR.contains(p)) { UpdateKit.pressUpdate(); repaint(); return; }
                if (autoR.contains(p) || autoRowR.contains(p)) {
                    UpdateKit.setAuto(!UpdateKit.auto);
                    toggleTimer.start();
                    repaint();
                    return;
                }
                for (int i = 0; i < segR.length; i++) {
                    if (segR[i].contains(p)) {
                        SettingsPanel.this.noiseLevel = i;
                        repaint();
                        SettingsPanel.this.onNoise.accept(i);
                        return;
                    }
                }
                if (toggleR.contains(p) || wakeRowR.contains(p)) {
                    SettingsPanel.this.wakeOn = !SettingsPanel.this.wakeOn;
                    toggleTimer.start();
                    repaint();
                    SettingsPanel.this.onWake.accept(SettingsPanel.this.wakeOn);
                }
            }
            public void mouseExited(MouseEvent e) {
                if (hoverClose || hoverChange || hoverUpdate || hoverWake || hoverAuto || hoverSeg != -1) {
                    hoverClose = hoverChange = hoverUpdate = hoverWake = hoverAuto = false;
                    hoverSeg = -1;
                    repaint();
                }
            }
        });

        addMouseMotionListener(new MouseMotionAdapter() {
            public void mouseMoved(MouseEvent e) {
                Point p = e.getPoint();
                boolean hc = closeR.contains(p);
                boolean hch = p.y >= 58 && keysR.contains(p);
                boolean hu = p.y >= 58 && updateR.contains(p);
                boolean hw = p.y >= 58 && (toggleR.contains(p) || wakeRowR.contains(p));
                boolean ha = p.y >= 58 && (autoR.contains(p) || autoRowR.contains(p));
                int hs = -1;
                if (p.y >= 58) {
                    for (int i = 0; i < segR.length; i++) {
                        if (segR[i].contains(p)) { hs = i; break; }
                    }
                }
                if (hc != hoverClose || hch != hoverChange || hu != hoverUpdate
                        || hw != hoverWake || ha != hoverAuto || hs != hoverSeg) {
                    hoverClose = hc; hoverChange = hch; hoverUpdate = hu;
                    hoverWake = hw; hoverAuto = ha; hoverSeg = hs;
                    repaint();
                }
            }
        });

        addMouseWheelListener(e -> {
            int maxScroll = Math.max(0, CONTENT_H - getHeight());
            if (maxScroll <= 0) { scrollY = 0; return; }
            scrollY = Math.max(0, Math.min(maxScroll, scrollY + e.getUnitsToScroll() * 14));
            repaint();
        });
    }

    void setWake(boolean on) { wakeOn = on; wakeAnim = on ? 1f : 0f; repaint(); }
    void setNoise(int lvl) { noiseLevel = lvl; repaint(); }

    /** Wraps a status message into at most maxLines lines that fit maxWidth. */
    private static String[] wrap(Graphics2D g2, String text, int maxWidth, int maxLines) {
        List<String> lines = new ArrayList<>();
        String rest = text == null ? "" : text.trim();
        if (rest.isEmpty()) return new String[]{""};
        FontMetrics fm = g2.getFontMetrics();
        while (!rest.isEmpty() && lines.size() < maxLines) {
            if (fm.stringWidth(rest) <= maxWidth) { lines.add(rest); rest = ""; break; }
            int cut = rest.length();
            while (cut > 0 && fm.stringWidth(rest.substring(0, cut) + "\u2026") > maxWidth) cut--;
            int sp = rest.lastIndexOf(' ', Math.max(0, cut));
            if (sp > 0) cut = sp;
            if (cut <= 0) break;
            lines.add(rest.substring(0, cut).trim());
            rest = rest.substring(cut).trim();
        }
        if (!rest.isEmpty() && !lines.isEmpty()) {
            int last = lines.size() - 1;
            String s = lines.get(last);
            while (!s.isEmpty() && fm.stringWidth(s + "\u2026") > maxWidth)
                s = s.substring(0, s.length() - 1);
            lines.set(last, s.trim() + "\u2026");
        }
        return lines.toArray(new String[0]);
    }

    private static void drawSubCard(Graphics2D g2, int x, int y, int w, int h) {
        RoundRectangle2D card = new RoundRectangle2D.Float(x + 0.5f, y + 0.5f, w - 1f, h - 1f, 14f, 14f);
        g2.setColor(new Color(255, 255, 255, 8));
        g2.fill(card);
        g2.setColor(new Color(255, 255, 255, 18));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(card);
    }

    private static void drawPillToggle(Graphics2D g2, int x, int y, float anim, boolean hover) {
        int tw = 44, th = 24;
        RoundRectangle2D track = new RoundRectangle2D.Float(x, y, tw, th, th, th);
        if (anim > 0.05f) {
            Color offCol = new Color(0x26283B);
            Color c1 = Theme.mix(offCol, new Color(0x38BDF8), anim);
            Color c2 = Theme.mix(offCol, new Color(0x8B5CF6), anim);
            g2.setPaint(new LinearGradientPaint(new Point2D.Float(x, y), new Point2D.Float(x + tw, y),
                    new float[]{0f, 1f}, new Color[]{c1, c2}));
        } else {
            g2.setColor(new Color(0x26283B));
        }
        g2.fill(track);
        g2.setColor(new Color(255, 255, 255, hover ? 64 : (anim > 0.5f ? 44 : 24)));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(track);
        float kd = th - 6f;
        float kx = x + 3f + (tw - kd - 6f) * anim;
        g2.setColor(Color.WHITE);
        g2.fill(new Ellipse2D.Double(kx, y + 3f, kd, kd));
    }

    private static int drawStatusChip(Graphics2D g2, int x, int y, String label, boolean active, Color accent) {
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        FontMetrics fm = g2.getFontMetrics();
        int dot = active ? 8 : 0;
        int cw = fm.stringWidth(label) + 16 + dot;
        int ch = 18;
        RoundRectangle2D chip = new RoundRectangle2D.Float(x, y, cw, ch, ch, ch);
        if (active) {
            g2.setColor(Theme.alpha(accent, 0.14));
            g2.fill(chip);
            g2.setColor(Theme.alpha(accent, 0.42));
        } else {
            g2.setColor(new Color(255, 255, 255, 10));
            g2.fill(chip);
            g2.setColor(new Color(255, 255, 255, 26));
        }
        g2.setStroke(new BasicStroke(1f));
        g2.draw(chip);
        int tx = x + 8;
        if (active) {
            g2.setColor(accent);
            g2.fill(new Ellipse2D.Double(x + 7, y + 6.5, 5, 5));
            tx += 8;
        }
        g2.setColor(active ? Theme.mix(accent, Color.WHITE, 0.35f) : Theme.TEXT3);
        g2.drawString(label, tx, y + (ch + fm.getAscent() - fm.getDescent()) / 2);
        return cw;
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);

        int w = getWidth(), h = getHeight();
        int maxScroll = Math.max(0, CONTENT_H - h);
        if (scrollY > maxScroll) scrollY = maxScroll;

        RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1, h - 1, 20, 20);
        g2.setColor(new Color(9, 8, 18, 242));
        g2.fill(rr);
        g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 14),
                0, 90, new Color(255, 255, 255, 0)));
        g2.fill(rr);
        g2.setColor(new Color(255, 255, 255, 28));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(rr);

        // ---- Header ----
        BrandLogo.drawSharp(g2, 20, 17, 22);
        g2.setFont(Fnt.get(Font.BOLD, 14.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Settings", 50, 33);
        FontMetrics sfm = g2.getFontMetrics();
        int tagX = 50 + sfm.stringWidth("Settings") + 8;
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        g2.setColor(Theme.TEXT3);
        g2.drawString(main.APP_NAME, tagX, 32);

        closeR.setBounds(w - 20 - 28, 14, 28, 28);
        if (hoverClose) {
            g2.setColor(new Color(255, 255, 255, 16));
            g2.fill(new Ellipse2D.Double(closeR.x, closeR.y, closeR.width, closeR.height));
        }
        g2.setColor(hoverClose ? Theme.TEXT : new Color(0xA3A5BA));
        g2.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        int cx = closeR.x + 14, cy = closeR.y + 14;
        g2.draw(new Line2D.Double(cx - 4, cy - 4, cx + 4, cy + 4));
        g2.draw(new Line2D.Double(cx + 4, cy - 4, cx - 4, cy + 4));

        // ---- Scrollable Glass Sub-Cards Area ----
        Shape prevClip = g2.getClip();
        g2.setClip(new RoundRectangle2D.Float(1, 56, w - 2, h - 57, 18, 18));
        int yOff = -scrollY;
        int cardX = 20, cardW = w - 40;

        // ---- Card 1: VOICE & AUDIO ----
        int c1y = 60 + yOff, c1h = 186;
        drawSubCard(g2, cardX, c1y, cardW, c1h);
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        g2.setColor(new Color(0x7B819E));
        g2.drawString("VOICE & AUDIO", cardX + 16, c1y + 21);

        wakeRowR.setBounds(cardX + 8, c1y + 28, cardW - 16, 56);
        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Wake PROTON", cardX + 16, c1y + 46);
        int wTitleEnd = cardX + 16 + g2.getFontMetrics().stringWidth("Wake PROTON") + 8;
        drawStatusChip(g2, wTitleEnd, c1y + 32,
                wakeOn ? "Listening" : "Off", wakeOn, new Color(0x34D399));

        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Say \u201CHey Proton\u201D \u2014 listens from tray", cardX + 16, c1y + 66);

        int tx = cardX + cardW - 16 - 44, ty = c1y + 39;
        toggleR.setBounds(tx, ty, 44, 24);
        drawPillToggle(g2, tx, ty, wakeAnim, hoverWake);

        // Internal divider
        g2.setColor(new Color(255, 255, 255, 14));
        g2.drawLine(cardX + 16, c1y + 84, cardX + cardW - 16, c1y + 84);

        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Noise cancellation", cardX + 16, c1y + 108);
        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Filters fans, hum & background noise", cardX + 16, c1y + 126);

        String[] names = {"Off", "Normal", "Strong"};
        int bx = cardX + 16, by = c1y + 140, bw = cardW - 32, bh = 30, sw = bw / 3;
        g2.setColor(new Color(255, 255, 255, 10));
        g2.fill(new RoundRectangle2D.Float(bx, by, bw, bh, bh, bh));
        g2.setColor(new Color(255, 255, 255, 20));
        g2.draw(new RoundRectangle2D.Float(bx, by, bw, bh, bh, bh));
        for (int i = 0; i < 3; i++) {
            segR[i].setBounds(bx + i * sw, by, i == 2 ? bw - 2 * sw : sw, bh);
            Rectangle r = segR[i];
            if (i == noiseLevel) {
                RoundRectangle2D pill = new RoundRectangle2D.Float(r.x + 3, r.y + 3, r.width - 6, r.height - 6, bh, bh);
                if (i == 0) {
                    g2.setColor(new Color(0x474B66));
                } else {
                    g2.setPaint(new LinearGradientPaint(
                            new Point2D.Float(r.x, r.y), new Point2D.Float(r.x + r.width, r.y),
                            new float[]{0f, 0.5f, 1f},
                            new Color[]{new Color(0x3B82F6), new Color(0xA855F7), new Color(0xEC4899)}));
                }
                g2.fill(pill);
            } else if (i == hoverSeg) {
                RoundRectangle2D pill = new RoundRectangle2D.Float(r.x + 3, r.y + 3, r.width - 6, r.height - 6, bh, bh);
                g2.setColor(new Color(255, 255, 255, 12));
                g2.fill(pill);
            }
            g2.setFont(Fnt.get(Font.BOLD, 11.5f));
            g2.setColor(i == noiseLevel ? Color.WHITE : (i == hoverSeg ? Theme.TEXT : Theme.TEXT2));
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(names[i], r.x + (r.width - fm.stringWidth(names[i])) / 2,
                    r.y + (r.height + fm.getAscent() - fm.getDescent()) / 2);
        }

        // ---- Card 2: AI PROVIDERS (BYOK) ----
        int c2y = c1y + c1h + 12, c2h = 80;
        drawSubCard(g2, cardX, c2y, cardW, c2h);
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        g2.setColor(new Color(0x7B819E));
        g2.drawString("AI PROVIDERS (BYOK)", cardX + 16, c2y + 21);

        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("API keys", cardX + 16, c2y + 42);

        int chipX = cardX + 16;
        int chipY = c2y + 51;
        boolean hasG = !main.googleKey.isEmpty();
        boolean hasO = !main.openrouterKey.isEmpty();
        if (hasG) {
            chipX += drawStatusChip(g2, chipX, chipY, "Google", true, new Color(0x34D399)) + 6;
        }
        if (hasO) {
            drawStatusChip(g2, chipX, chipY, "OpenRouter", true, new Color(0x38BDF8));
        }
        if (!hasG && !hasO) {
            drawStatusChip(g2, chipX, chipY, "No keys set", false, Theme.TEXT3);
        }

        int pw = 76, ph = 26, px = cardX + cardW - 16 - pw, py = c2y + 34;
        keysR.setBounds(px - 6, c2y + 24, pw + 12, 46);
        RoundRectangle2D chBtn = new RoundRectangle2D.Float(px, py, pw, ph, ph, ph);
        g2.setColor(new Color(255, 255, 255, hoverChange ? 30 : 18));
        g2.fill(chBtn);
        g2.setColor(hoverChange ? Theme.alpha(new Color(0x38BDF8), 0.55) : new Color(255, 255, 255, 36));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(chBtn);
        g2.setFont(Fnt.get(Font.BOLD, 11f));
        g2.setColor(Theme.TEXT);
        FontMetrics fm2 = g2.getFontMetrics();
        g2.drawString("Change", px + (pw - fm2.stringWidth("Change")) / 2,
                py + (ph + fm2.getAscent() - fm2.getDescent()) / 2);

        // ---- Card 3: SYSTEM & UPDATES ----
        int c3y = c2y + c2h + 12, c3h = 172;
        drawSubCard(g2, cardX, c3y, cardW, c3h);
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        g2.setColor(new Color(0x7B819E));
        g2.drawString("SYSTEM & UPDATES", cardX + 16, c3y + 21);

        String repo = UpdateKit.OWNER + "/" + UpdateKit.REPO;
        g2.setFont(Fnt.get(Font.PLAIN, 9.5f));
        g2.setColor(Theme.TEXT3);
        FontMetrics rf = g2.getFontMetrics();
        g2.drawString(repo, cardX + cardW - 16 - rf.stringWidth(repo), c3y + 21);

        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Updates", cardX + 16, c3y + 45);

        int ubw = 114, ubh = 28;
        int ubx = cardX + cardW - 16 - ubw, uby = c3y + 34;
        updateR.setBounds(ubx, uby, ubw, ubh);
        boolean busy = UpdateKit.isBusy();
        RoundRectangle2D updateBtn = new RoundRectangle2D.Float(ubx, uby, ubw, ubh, ubh, ubh);
        if (busy) {
            g2.setColor(new Color(0x3A3550));
            g2.fill(updateBtn);
        } else {
            g2.setPaint(new LinearGradientPaint(
                    new Point2D.Float(ubx, uby), new Point2D.Float(ubx + ubw, uby),
                    new float[]{0f, 0.5f, 1f},
                    new Color[]{new Color(0x38BDF8), new Color(0x8B5CF6), new Color(0xEC4899)}));
            g2.fill(updateBtn);
        }
        g2.setColor(new Color(255, 255, 255, busy ? 30 : (hoverUpdate ? 120 : 58)));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(updateBtn);
        String updateLabel = UpdateKit.state == UpdateKit.IDLE ? "Check Updates" : UpdateKit.buttonLabel();
        g2.setFont(Fnt.get(Font.BOLD, 10.5f));
        g2.setColor(busy ? new Color(0xC3C5D6) : Color.WHITE);
        FontMetrics uf = g2.getFontMetrics();
        g2.drawString(updateLabel, ubx + (ubw - uf.stringWidth(updateLabel)) / 2,
                uby + (ubh + uf.getAscent() - uf.getDescent()) / 2);

        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Version: " + main.APP_VERSION, cardX + 16, c3y + 64);

        String stText = UpdateKit.state == UpdateKit.IDLE
                ? ("Ready \u00B7 " + UpdateKit.BRANCH)
                : UpdateKit.message;
        Color stColor = UpdateKit.state == UpdateKit.IDLE ? Theme.TEXT3 : UpdateKit.statusColor();
        g2.setFont(Fnt.get(Font.PLAIN, 10f));
        g2.setColor(stColor);
        String[] lines = wrap(g2, stText, cardW - 32 - ubw - 10, 2);
        int ly = c3y + 80;
        for (String line : lines) {
            g2.drawString(line, cardX + 16, ly);
            ly += 13;
        }

        // Internal divider
        g2.setColor(new Color(255, 255, 255, 14));
        g2.drawLine(cardX + 16, c3y + 106, cardX + cardW - 16, c3y + 106);

        autoRowR.setBounds(cardX + 8, c3y + 110, cardW - 16, 54);
        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Auto update", cardX + 16, c3y + 131);
        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Checks GitHub every 10 minutes", cardX + 16, c3y + 150);

        int atx = cardX + cardW - 16 - 44, aty = c3y + 124;
        autoR.setBounds(atx, aty, 44, 24);
        drawPillToggle(g2, atx, aty, autoAnim, hoverAuto);

        // ---- Centered Bottom Brand Footer ----
        String footer = main.APP_NAME + " " + main.APP_VERSION + " \u00B7 " + main.APP_COPYRIGHT_SHORT;
        g2.setFont(Fnt.get(Font.PLAIN, 11f));
        g2.setColor(new Color(148, 163, 184, 150));
        FontMetrics bfm = g2.getFontMetrics();
        g2.drawString(footer, (w - bfm.stringWidth(footer)) / 2, c3y + c3h + 24);

        g2.setClip(prevClip);
        g2.dispose();
    }
}

interface MicListener {
    void onSpeechEnd(MicCapture src);   // user spoke and then went quiet
    void onNoSpeech(MicCapture src);    // nothing heard for a long time
    void onFail(MicCapture src);        // microphone problem
}

class MicCapture extends Thread {
    static final long SILENCE_MS    = 950;    // quiet time that ends an utterance
    static final long MIN_SPEECH_MS = 160;    // shorter blips are treated as noise
    static final long NO_SPEECH_MS  = 9000;   // give up if nobody talks
    static final long MAX_TOTAL_MS  = 40000;  // hard cap

    private final S s;
    private final MicListener listener;
    private volatile boolean running = true;
    private TargetDataLine line;
    private final ByteArrayOutputStream rec = new ByteArrayOutputStream();
    private volatile AudioFormat fmt;

    private volatile boolean heardSpeech = false;
    private volatile int speechStartByte = 0;
    private volatile double maxRms = 0;

    MicCapture(S s, MicListener listener) {
        this.s = s;
        this.listener = listener;
        setDaemon(true);
        setName("proton-mic");
    }

    private static double thr(double noise) {
        return Math.max(0.012, Math.min(0.06, noise * 3.0)) * NoiseSuppressor.vadBoost();
    }

    public void run() {
        try {
            fmt = new AudioFormat(16000f, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
            if (!AudioSystem.isLineSupported(info)) {
                fmt = new AudioFormat(44100f, 16, 1, true, false);
                info = new DataLine.Info(TargetDataLine.class, fmt);
            }
            if (!AudioSystem.isLineSupported(info)) {
                running = false;
                listener.onFail(this);
                return;
            }
            line = (TargetDataLine) AudioSystem.getLine(info);
            line.open(fmt, 8192);
            line.start();
            s.micLive = true;
            s.micHeard = false;

            final double sr = fmt.getSampleRate();
            final int preRoll = ((int) (sr * 2 * 0.45)) & ~1;
            byte[] buf = new byte[2048];
            final NoiseSuppressor nsp = new NoiseSuppressor((float) sr);   // noise cancellation (see Settings)

            long t0 = System.currentTimeMillis();
            double noise = 0.006, threshold = 0.015;
            double calibMs = 0, calibSum = 0;
            double loudMs = 0;
            int loudStart = 0;
            long speechStartMs = 0, lastVoiceMs = 0;

            while (running) {
                int n = line.read(buf, 0, buf.length);
                if (n <= 0) continue;
                if (NoiseSuppressor.level > 0) nsp.processInPlace(buf, n & ~1);   // cleaned audio feeds BOTH the VAD and Whisper
                int before;
                synchronized (rec) { before = rec.size(); rec.write(buf, 0, n); }

                int count = n / 2;
                double sum = 0;
                for (int i = 0; i < count; i++) {
                    int idx = i * 2;
                    int lo = buf[idx] & 0xFF;
                    int hi = buf[idx + 1];
                    short v = (short) ((hi << 8) | lo);
                    double f = v / 32768.0;
                    sum += f * f;
                }
                double rms = Math.sqrt(sum / Math.max(1, count));
                if (rms > maxRms) maxRms = rms;
                double boosted = Math.max(0, rms - 0.002) * 15.0;
                float lvl = (float) Math.min(1.0, boosted);
                s.liveLevel = lvl;
                if (lvl > 0.03f) s.micLastData = System.currentTimeMillis();

                long now = System.currentTimeMillis();
                double chunkMs = n * 1000.0 / (sr * 2);

                if (calibMs < 300) {
                    // measure ambient noise first
                    calibSum += rms * chunkMs;
                    calibMs += chunkMs;
                    if (calibMs >= 300) {
                        noise = Math.min(0.02, calibSum / calibMs);
                        threshold = thr(noise);
                    }
                } else if (!heardSpeech) {
                    if (rms > threshold) {
                        if (loudMs == 0) loudStart = before;
                        loudMs += chunkMs;
                        if (loudMs >= 120) {
                            heardSpeech = true;
                            s.micHeard = true;
                            speechStartMs = now;
                            lastVoiceMs = now;
                            speechStartByte = Math.max(0, loudStart - preRoll) & ~1;
                        }
                    } else {
                        loudMs = 0;
                        noise = noise * 0.95 + rms * 0.05;
                        threshold = thr(noise);
                    }
                    if (!heardSpeech && now - t0 > NO_SPEECH_MS) {
                        running = false;
                        listener.onNoSpeech(this);
                        break;
                    }
                } else {
                    if (rms > threshold * 0.7) lastVoiceMs = now;
                    long quiet = now - lastVoiceMs;
                    if (quiet > SILENCE_MS) {
                        if (lastVoiceMs - speechStartMs >= MIN_SPEECH_MS) {
                            running = false;
                            listener.onSpeechEnd(this);
                            break;
                        }
                        // just a click / cough -- keep waiting for real speech
                        heardSpeech = false;
                        s.micHeard = false;
                        loudMs = 0;
                    } else if (now - t0 > MAX_TOTAL_MS) {
                        running = false;
                        listener.onSpeechEnd(this);
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            if (running) {
                running = false;
                listener.onFail(this);
            }
        } finally {
            s.micLive = false;
            if (line != null) {
                try { line.stop();  } catch (Exception ignored) {}
                try { line.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** Stops recording and returns a WAV of the spoken part, or null if nothing was said. */
    byte[] stopAndGetAudio() {
        running = false;
        if (line != null) try { line.stop(); } catch (Exception ignored) {}
        try { join(800); } catch (InterruptedException ignored) {}
        byte[] pcm;
        synchronized (rec) { pcm = rec.toByteArray(); }
        int start = 0;
        if (heardSpeech) start = Math.min(speechStartByte, pcm.length) & ~1;
        else if (maxRms < 0.008) return null;
        if (pcm.length - start < 6400) return null;
        try {
            float sr = fmt != null ? fmt.getSampleRate() : 16000f;
            byte[] cut = Arrays.copyOfRange(pcm, start, pcm.length);
            return Brain.toWav(cut, (int) sr);
        } catch (Throwable t) { return null; }
    }

    void stopCapture() {
        running = false;
        if (line != null) try { line.stop(); } catch (Exception ignored) {}
    }
}

/* =============================================================== */
/*  UI PANELS                                                      */
/* =============================================================== */

@SuppressWarnings("serial")
class AmbientPanel extends JPanel {
    // Phase 2 Module A: static background is pre-rendered once into backBuffer.
    // Rebuilt only when width/height changes; paint is a single drawImage (zero-GC).
    private BufferedImage backBuffer;
    private int bufW = -1, bufH = -1;

    AmbientPanel() { setOpaque(true); setBackground(Theme.BG); }

    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        if (backBuffer == null || w != bufW || h != bufH) rebuildBackBuffer(w, h);
        // Single blit -- no per-frame allocation.
        g.drawImage(backBuffer, 0, 0, null);
    }

    private void rebuildBackBuffer(int w, int h) {
        if (backBuffer == null || bufW != w || bufH != h) {
            backBuffer = new BufferedImage(Math.max(1, w), Math.max(1, h),
                    BufferedImage.TYPE_INT_ARGB);
            bufW = w; bufH = h;
        }
        Graphics2D g2 = backBuffer.createGraphics();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);

            double mn = Math.min(w, h);

            g2.setColor(Theme.BG);
            g2.fillRect(0, 0, w, h);

            blob(g2, w * 0.19, h * 0.20, mn * 0.36, new Color(43, 107, 255, 56));
            blob(g2, w * 0.83, h * 0.22, mn * 0.34, new Color(168, 85, 247, 48));
            blob(g2, w * 0.76, h * 0.88, mn * 0.44, new Color(255, 77, 208, 40));
            blob(g2, w * 0.15, h * 0.88, mn * 0.40, new Color(56, 110, 255, 28));

            int step = 36;
            double mx = w / 2.0, my = h * 0.42;
            double mr = Math.max(w, h) * 0.55;
            for (int y = step / 2; y < h; y += step) {
                for (int x = step / 2; x < w; x += step) {
                    double d = Math.hypot(x - mx, y - my) / mr;
                    if (d >= 1) continue;
                    int a = (int) (30 * (1 - d * d));
                    if (a <= 0) continue;
                    g2.setColor(new Color(255, 255, 255, a));
                    g2.fillRect(x, y, 1, 1);
                }
            }

            double vr = Math.hypot(w, h) * 0.62;
            RadialGradientPaint vg = new RadialGradientPaint(
                new Point2D.Double(mx, h * 0.46), (float) vr,
                new float[]{0f, 0.34f, 1f},
                new Color[]{new Color(0,0,0,0), new Color(0,0,0,0), new Color(0,0,0,205)});
            g2.setPaint(vg);
            g2.fillRect(0, 0, w, h);
        } finally {
            g2.dispose();
        }
    }

    private void blob(Graphics2D g2, double x, double y, double r, Color c) {
        RadialGradientPaint p = new RadialGradientPaint(
            new Point2D.Double(x, y), (float) r,
            new float[]{0f, 1f},
            new Color[]{c, new Color(c.getRed(), c.getGreen(), c.getBlue(), 0)});
        g2.setPaint(p);
        g2.fill(new Ellipse2D.Double(x - r, y - r, r * 2, r * 2));
    }
}

final class Icons {
    private static AffineTransform unit(double cx, double cy, double size) {
        double sc = size / 24.0;
        AffineTransform t = new AffineTransform();
        t.translate(cx - 12 * sc, cy - 12 * sc);
        t.scale(sc, sc);
        return t;
    }

    static void mic(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new RoundRectangle2D.Double(9, 2.6, 6, 11, 6, 6));
        g2.draw(new Arc2D.Double(5.5, 5.0, 13, 13, 180, 180, Arc2D.OPEN));
        g2.draw(new Line2D.Double(12, 18, 12, 21.4));
        g2.setTransform(old);
    }
    static void spark(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        Path2D p = new Path2D.Double();
        p.moveTo(12, 3.4); p.lineTo(14, 8.7); p.lineTo(19.3, 10.7);
        p.lineTo(14, 12.7); p.lineTo(12, 18); p.lineTo(10, 12.7);
        p.lineTo(4.7, 10.7); p.lineTo(10, 8.7); p.closePath();
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(p);
        g2.setTransform(old);
    }
    static void clock(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Ellipse2D.Double(3.4, 3.4, 17.2, 17.2));
        g2.draw(new Line2D.Double(12, 7.4, 12, 12));
        g2.draw(new Line2D.Double(12, 12, 15, 13.9));
        g2.setTransform(old);
    }
    static void gear(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Ellipse2D.Double(9, 9, 6, 6));
        double[][] sp = {
            {12,2.8,12,5.1},{12,18.9,12,21.2},{21.2,12,18.9,12},{5.1,12,2.8,12},
            {18.5,5.5,16.9,7.1},{7.1,16.9,5.5,18.5},{18.5,18.5,16.9,16.9},{7.1,7.1,5.5,5.5}
        };
        for (double[] a : sp) g2.draw(new Line2D.Double(a[0], a[1], a[2], a[3]));
        g2.setTransform(old);
    }
    static void panel(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new RoundRectangle2D.Double(3, 4.5, 18, 15, 7, 7));
        g2.draw(new Line2D.Double(9.5, 4.5, 9.5, 19.5));
        g2.setTransform(old);
    }
    static void arrow(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Line2D.Double(5, 12, 18, 12));
        Path2D p = new Path2D.Double();
        p.moveTo(13, 6.5); p.lineTo(18.5, 12); p.lineTo(13, 17.5);
        g2.draw(p);
        g2.setTransform(old);
    }
    static void clip(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        Path2D p = new Path2D.Double();
        p.moveTo(16.5, 7.5); p.lineTo(16.5, 15);
        p.curveTo(16.5, 17.5, 14.5, 19.5, 12, 19.5);
        p.curveTo(9.5, 19.5, 7.5, 17.5, 7.5, 15);
        p.lineTo(7.5, 8.5);
        p.curveTo(7.5, 7, 8.6, 5.9, 10, 5.9);
        p.curveTo(11.4, 5.9, 12.5, 7, 12.5, 8.5);
        p.lineTo(12.5, 15.5);
        p.curveTo(12.5, 16.4, 11.9, 17, 11, 17);
        p.curveTo(10.1, 17, 9.5, 16.4, 9.5, 15.5);
        p.lineTo(9.5, 9);
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(p);
        g2.setTransform(old);
    }
}

@SuppressWarnings("serial")
class GlassOverlay extends JPanel {
    private final S s;
    private String tip;
    private int tipX, tipY;
    GlassOverlay(S s) { this.s = s; setOpaque(false); setLayout(null); }
    public boolean contains(int x, int y) { return false; }
    void showTip(String text, int x, int y) {
        if (tip != null && tip.equals(text) && x == tipX && y == tipY) return;
        tip = text; tipX = x; tipY = y;
        repaint();
    }
    void hideTip() { if (tip != null) { tip = null; repaint(); } }
    protected void paintComponent(Graphics g) {
        boolean showVersion = (s == null) || (!s.companionMode && s.morphProgress < 0.08f);
        if (tip == null && !showVersion) return;
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        if (showVersion && getWidth() > 260 && getHeight() > 200) {
            float fade = (s == null) ? 1f : Math.max(0f, 1f - s.morphProgress / 0.08f);
            int alpha = Math.round(115 * fade);
            if (alpha > 2) {
                g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
                FontMetrics vfm = g2.getFontMetrics();
                String ver = main.APP_VERSION;
                int vx = getWidth() - 14 - vfm.stringWidth(ver);
                int vy = getHeight() - 10 - vfm.getDescent();
                g2.setColor(new Color(180, 188, 212, alpha));
                g2.drawString(ver, vx, vy);
            }
        }

        if (tip != null) {
            Font f = Fnt.get(Font.BOLD, 11.5f);
            g2.setFont(f);
            FontMetrics fm = g2.getFontMetrics();
            int padX = 10, padY = 6;
            int tw = fm.stringWidth(tip);
            int th = fm.getHeight();
            int w = tw + padX * 2, h = th + padY * 2;
            int x = tipX, y = tipY - h / 2;
            RoundRectangle2D rr = new RoundRectangle2D.Float(x, y, w, h, 9, 9);
            g2.setColor(new Color(12, 10, 22, 246));
            g2.fill(rr);
            g2.setColor(new Color(255, 255, 255, 24));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);
            g2.setColor(new Color(0xDF, 0xE1, 0xEE));
            g2.drawString(tip, x + padX, y + padY + fm.getAscent());
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class IconButton extends JComponent {
    interface Painter {
        void paint(Graphics2D g2, double cx, double cy, double size, Color c, float sw);
    }
    private final Painter painter;
    private final double  iconSize;
    private final float   strokeW;
    private final boolean hasBg;
    private final boolean railStyle;

    float   alpha  = 1f;
    boolean hover  = false;
    boolean active = false;
    private Runnable onClick;

    IconButton(Painter p, double iconSize, float strokeW, boolean hasBg, boolean railStyle) {
        this.painter = p;
        this.iconSize = iconSize;
        this.strokeW = strokeW;
        this.hasBg = hasBg;
        this.railStyle = railStyle;
        setOpaque(false);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { hover = true;  repaint(); }
            public void mouseExited (MouseEvent e) { hover = false; repaint(); }
            public void mouseClicked(MouseEvent e) {
                if (!SwingUtilities.isLeftMouseButton(e)) return;
                if (onClick != null) onClick.run();
            }
        });
    }

    void setActive(boolean a) { if (active == a) return; active = a; repaint(); }
    void setAlpha(float a)    { alpha = Math.max(0f, Math.min(1f, a)); repaint(); }
    void setOnClick(Runnable r) { this.onClick = r; }

    protected void paintComponent(Graphics g) {
        if (alpha < 0.02f) return;
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        int w = getWidth(), h = getHeight();
        float a = alpha;

        if (hasBg) {
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1, h - 1, 13, 13);
            if (active) {
                LinearGradientPaint lg = new LinearGradientPaint(
                    new Point2D.Float(0, 0), new Point2D.Float(w, h),
                    new float[]{0f, 0.5f, 1f},
                    new Color[]{
                        Theme.alpha(new Color(43, 107, 255), a * 0.22),
                        Theme.alpha(new Color(168, 85, 247), a * 0.20),
                        Theme.alpha(new Color(255, 77, 208), a * 0.16)});
                g2.setPaint(lg);
                g2.fill(rr);
                g2.setColor(Theme.alpha(Color.WHITE, a * 0.10));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
            } else if (hover) {
                g2.setColor(Theme.alpha(Color.WHITE, a * 0.065));
                g2.fill(rr);
            }
        }

        Color icon;
        if (active)     icon = Theme.alpha(new Color(0xC9A0FF), a);
        else if (hover) icon = Theme.alpha(new Color(0xD6D8E6), a);
        else            icon = Theme.alpha(railStyle ? new Color(0x6F7189)
                                                     : new Color(0x7C7E96), a);
        painter.paint(g2, w / 2.0, h / 2.0, iconSize, icon, strokeW);
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class SendButton extends JComponent {
    float   alpha = 0f;
    boolean hover = false;
    private Runnable onClick;

    SendButton(Runnable onClick) {
        this.onClick = onClick;
        setOpaque(false);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { hover = true;  repaint(); }
            public void mouseExited (MouseEvent e) { hover = false; repaint(); }
            public void mouseClicked(MouseEvent e) {
                if (!SwingUtilities.isLeftMouseButton(e)) return;
                if (SendButton.this.onClick != null) SendButton.this.onClick.run();
            }
        });
    }

    protected void paintComponent(Graphics g) {
        if (alpha < 0.02f) return;
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();
        RoundRectangle2D rr = new RoundRectangle2D.Float(0, 0, w, h, h, h);
        LinearGradientPaint lg = new LinearGradientPaint(
            new Point2D.Float(0, 0), new Point2D.Float(w, h),
            new float[]{0f, 0.34f, 0.66f, 1f},
            new Color[]{new Color(43, 107, 255), new Color(124, 91, 255),
                        new Color(184, 85, 247), new Color(255, 77, 208)});
        g2.setPaint(lg);
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Math.max(0f, Math.min(1f, alpha))));
        g2.fill(rr);
        g2.setColor(new Color(255, 255, 255, (int) (46 * Math.max(0f, Math.min(1f, alpha)))));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(rr);

        Font f = Fnt.get(Font.BOLD, 13f);
        g2.setFont(f);
        FontMetrics fm = g2.getFontMetrics();
        String label = "Send";
        int tw = fm.stringWidth(label);
        int arrowW = 14, gap = 8;
        int total = tw + gap + arrowW;
        int tx = (w - total) / 2;
        int ty = (h + fm.getAscent() - fm.getDescent()) / 2;
        g2.setColor(Color.WHITE);
        g2.drawString(label, tx, ty);
        Icons.arrow(g2, tx + tw + gap + arrowW / 2.0, h / 2.0, 15, Color.WHITE, 2.2f);
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class RailPanel extends JPanel {
    private final S s;
    private final GlassOverlay glass;
    private static final int W = 74, BTN = 42, GAP = 6;
    final IconButton[] btns = new IconButton[5];
    private final String[] tips = {"Assistant", "Voice", "Clear memory", "Settings", "Collapse"};
    private int activeIndex = 0;
    private boolean brandHover = false;
    private final Rectangle brandTileR = new Rectangle(17, 13, 40, 40);

    RailPanel(S s, GlassOverlay glass) {
        this.s = s;
        this.glass = glass;
        setOpaque(false);
        setPreferredSize(new Dimension(W, 100));
        setLayout(null);
        addMouseMotionListener(new MouseMotionAdapter() {
            public void mouseMoved(MouseEvent e) {
                boolean h = brandTileR.contains(e.getPoint());
                if (h != brandHover) { brandHover = h; repaint(); }
            }
        });
        addMouseListener(new MouseAdapter() {
            public void mouseExited(MouseEvent e) {
                if (brandHover) { brandHover = false; repaint(); }
            }
        });

        IconButton.Painter[] painters = {
            Icons::spark, Icons::mic, Icons::clock, Icons::gear, Icons::panel
        };

        for (int i = 0; i < 5; i++) {
            final int idx = i;
            final IconButton b = new IconButton(painters[i], 19, 1.6f, true, true);
            b.setActive(i == 0);
            b.setOnClick(() -> {
                Window w = SwingUtilities.getWindowAncestor(RailPanel.this);
                if (!(w instanceof ProtonFrame)) return;
                ProtonFrame f = (ProtonFrame) w;
                if (idx == 4) {
                    f.collapseComposer();
                    return;
                }
                if (idx == 2) {
                    f.brain.clearSession();
                    f.s.transcript = "\u201C session memory cleared \u201D";
                    f.s.transcriptTtl = 3f;
                    return;
                }
                if (idx == 0) {
                    // Assistant Mode: workstation, single-turn mic, dock visible.
                    f.setAssistantMode();
                    return;
                }
                if (idx == 1) {
                    // Voice Mode: voice stage, dock hidden, continuous loop.
                    if (f.s.mode == AppMode.VOICE) {
                        f.toggleMic(); // already hands-free; no-op unless idle
                    } else {
                        f.setVoiceMode();
                    }
                    return;
                }
                if (idx == 3) {
                    // Settings: opens the settings card (wake word toggle).
                    f.toggleSettings();
                    return;
                }
                activeIndex = idx;
                for (int k = 0; k < 4; k++) btns[k].setActive(k == activeIndex);
            });
            b.addMouseListener(new MouseAdapter() {
                public void mouseEntered(MouseEvent e) {
                    Point p = SwingUtilities.convertPoint(b, b.getWidth() + 10, b.getHeight() / 2, glass);
                    glass.showTip(tips[idx], p.x, p.y);
                }
                public void mouseExited(MouseEvent e) { glass.hideTip(); }
            });
            btns[i] = b;
            add(b);
        }
    }

    /** Mode markers: 0 = Assistant, 1 = Voice. Drives the side indicator bar. */
    void setModeMarker(int idx) {
        if (idx < 0 || idx > 3) return;
        activeIndex = idx;
        for (int k = 0; k < 4; k++) btns[k].setActive(k == activeIndex);
    }

    int getModeMarker() { return activeIndex; }

    public void doLayout() {
        int h = getHeight();
        int x = (W - BTN) / 2;
        int y = 66;
        for (int i = 0; i < 4; i++) { btns[i].setBounds(x, y, BTN, BTN); y += BTN + GAP; }
        btns[4].setBounds(x, h - 16 - BTN, BTN, BTN);
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();
        // Kinetic morph: peripheral chrome cross-fades as the window compresses.
        float fade = 1f - s.morphProgress;
        if (fade <= 0.01f) { g2.dispose(); return; }
        if (fade < 1f) g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, fade));
        g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 9),
                                      0, h, new Color(255, 255, 255, 2)));
        g2.fillRect(0, 0, w, h);
        g2.setColor(new Color(255, 255, 255, 13));
        g2.drawLine(w - 1, 0, w - 1, h);

        int ls = 40;
        int lx = (w - ls) / 2;
        int ly = 13;
        brandTileR.setBounds(lx, ly, ls, ls);
        if (brandHover) {
            float gcx = lx + ls / 2f, gcy = ly + ls / 2f;
            g2.setPaint(new RadialGradientPaint(new Point2D.Float(gcx, gcy), 26f,
                    new float[]{0f, 0.6f, 1f},
                    new Color[]{Theme.alpha(new Color(0x38BDF8), 0.24),
                                Theme.alpha(new Color(0xA855F7), 0.12),
                                new Color(0, 0, 0, 0)}));
            g2.fill(new Ellipse2D.Float(gcx - 26f, gcy - 26f, 52f, 52f));
        }
        RoundRectangle2D logoTile = new RoundRectangle2D.Float(lx + 0.5f, ly + 0.5f, ls - 1f, ls - 1f, 13, 13);
        g2.setColor(new Color(255, 255, 255, brandHover ? 22 : 13));
        g2.fill(logoTile);
        g2.setColor(brandHover ? Theme.alpha(new Color(0x38BDF8), 0.45) : new Color(255, 255, 255, 26));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(logoTile);
        BrandLogo.drawSharp(g2, lx + (ls - 32) / 2, ly + (ls - 32) / 2, 32);

        if (activeIndex >= 0 && activeIndex < 4) {
            IconButton ab = btns[activeIndex];
            if (ab != null) {
                int ay = ab.getY() + ab.getHeight() / 2 - 10;
                LinearGradientPaint marker = new LinearGradientPaint(
                    new Point2D.Float(0, ay), new Point2D.Float(0, ay + 20),
                    new float[]{0f, 0.5f, 1f},
                    new Color[]{new Color(43, 107, 255), new Color(168, 85, 247),
                                new Color(255, 77, 208)});
                g2.setPaint(marker);
                g2.fill(new RoundRectangle2D.Float(-1, ay, 3, 20, 3, 3));
            }
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class TopBar extends JPanel {
    private final S s;

    TopBar(S s) {
        this.s = s;
        setOpaque(false);
        setPreferredSize(new Dimension(100, 48));
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        int h = getHeight();
        int cy = h / 2 + 2;
        // Kinetic morph: peripheral chrome cross-fades as the window compresses.
        float fade = 1f - s.morphProgress;
        if (fade <= 0.01f) { g2.dispose(); return; }
        if (fade < 1f) g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, fade));

        int dx = 28;
        Color dotCol;
        if (s.thinking)        dotCol = new Color(0x8CE9FF);
        else if (s.micActive)  dotCol = new Color(0x3DDC97);
        else if (s.speaking)   dotCol = new Color(0xC9A0FF);
        else                   dotCol = Theme.GREY;
        double pulse = 0.5 + 0.5 * Math.sin(System.currentTimeMillis() / 500.0);
        Color halo;
        if (s.thinking)        halo = new Color(120, 180, 255, (int) (14 + pulse * 12));
        else if (s.micActive)  halo = new Color(126, 224, 168, (int) (14 + pulse * 12));
        else if (s.speaking)   halo = new Color(190, 140, 255, (int) (14 + pulse * 12));
        else                   halo = new Color(67, 69, 90, 20);

        g2.setColor(halo);
        g2.fill(new Ellipse2D.Double(dx - 5, cy - 5, 10, 10));
        g2.setColor(dotCol);
        g2.fill(new Ellipse2D.Double(dx - 3.5, cy - 3.5, 7, 7));

        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(new Color(0xECEEF8));
        FontMetrics fm = g2.getFontMetrics();
        int tx = dx + 16;
        g2.drawString("P R O T O N", tx, cy + fm.getAscent() / 2 - 1);
        tx += fm.stringWidth("P R O T O N") + 10;
        g2.setColor(new Color(255, 255, 255, 32));
        g2.drawLine(tx, cy - 7, tx, cy + 7);
        tx += 11;

        String st = s.thinking ? "Thinking"
                  : s.micActive ? (s.micHeard ? "Hearing you" : "Listening")
                  : s.speaking ? "Speaking"
                  : "Standby";
        Color stCol = s.thinking ? new Color(0x7CC4FF)
                    : s.micActive ? new Color(0x9A9CB4)
                    : s.speaking ? new Color(0xB98BFF)
                    : Theme.TEXT3;
        g2.setFont(Fnt.get(Font.PLAIN, 12.5f));
        g2.setColor(stCol);
        g2.drawString(st, tx, cy + fm.getAscent() / 2 - 1);
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class StagePanel extends JPanel {
    final HeadlinePanel headline;
    final OrbPanel      orb;
    final StatusPanel   status;
    StagePanel(S s) {
        setOpaque(false);
        setLayout(new BorderLayout());
        headline = new HeadlinePanel(s);
        orb      = new OrbPanel(s);
        status   = new StatusPanel(s);
        add(headline, BorderLayout.NORTH);
        add(orb,      BorderLayout.CENTER);
        add(status,   BorderLayout.SOUTH);
    }
}

@SuppressWarnings("serial")
class HeadlinePanel extends JPanel {
    private final S s;
    private static final String S1 = "AI Powered ";
    private static final String S2 = "Voice Control";
    private static final String S3 = " and Instant Assistance";

    HeadlinePanel(S s) {
        this.s = s;
        setOpaque(false);
        setPreferredSize(new Dimension(100, 36));
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        FontRenderContext frc = g2.getFontRenderContext();
        // Kinetic morph: peripheral chrome cross-fades as the window compresses.
        float fade = 1f - s.morphProgress;
        if (fade <= 0.01f) { g2.dispose(); return; }
        if (fade < 1f) g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, fade));

        float base = 18.5f;
        Font fDim = Fnt.get(Font.PLAIN, base);
        Font fAcc = Fnt.get(Font.BOLD, base);
        TextLayout l1 = new TextLayout(S1, fDim, frc);
        TextLayout l2 = new TextLayout(S2, fAcc, frc);
        TextLayout l3 = new TextLayout(S3, fDim, frc);
        double total = l1.getAdvance() + l2.getAdvance() + l3.getAdvance();
        double avail = getWidth() - 48;
        if (total > avail && avail > 50) {
            float scale = (float)(avail / total);
            base *= scale;
            fDim = Fnt.get(Font.PLAIN, base);
            fAcc = Fnt.get(Font.BOLD, base);
            l1 = new TextLayout(S1, fDim, frc);
            l2 = new TextLayout(S2, fAcc, frc);
            l3 = new TextLayout(S3, fDim, frc);
            total = l1.getAdvance() + l2.getAdvance() + l3.getAdvance();
        }
        double x = (getWidth() - total) / 2.0;
        double y = getHeight() / 2.0 + (l1.getAscent() - l1.getDescent()) / 2.0;

        float tp = s.thinkPhase;
        Color dimC = Theme.mix(Theme.TEXT_DIM, new Color(0x5A7898), tp);
        g2.setColor(dimC);
        g2.fill(l1.getOutline(AffineTransform.getTranslateInstance(x, y)));
        g2.fill(l3.getOutline(AffineTransform.getTranslateInstance(
            x + l1.getAdvance() + l2.getAdvance(), y)));

        Shape accShape = l2.getOutline(AffineTransform.getTranslateInstance(
            x + l1.getAdvance(), y));
        Rectangle2D b = accShape.getBounds2D();
        if (b.getWidth() > 1 && b.getHeight() > 1) {
            Color[] pal = Theme.palette(tp);
            LinearGradientPaint gp = new LinearGradientPaint(
                new Point2D.Double(b.getMinX(), b.getMinY()),
                new Point2D.Double(b.getMaxX(), b.getMaxY()),
                new float[]{0f, 0.34f, 0.62f, 1f},
                new Color[]{pal[0], pal[2], pal[3], pal[4]});
            g2.setPaint(gp);
            g2.fill(accShape);
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class OrbPanel extends JPanel {
    private final S s;

    // Siri wake overlay: 0..1 bloom factor + mini-chrome suppression.
    private float activation = 1f;
    private boolean siriMode = false;

    void setActivation(float a) {
        if (a < 0f) a = 0f; else if (a > 1f) a = 1f;
        activation = a;
    }
    float getActivation() { return activation; }
    void setSiriMode(boolean on) { siriMode = on; }

    // Phase 2 Module A: clamped wireframe stride cuts trig evals ~30%.
    private static final int LATN = 22, LONN = 36, STRIDE = LONN + 1;
    private static final int COUNT = (LATN + 1) * STRIDE;
    private static final int BUCKETS = 8;
    private static final float[] BUCKET_ALPHA = {
        0.045f, 0.070f, 0.105f, 0.150f, 0.210f, 0.300f, 0.425f, 0.605f };

    // Phase 2 Module A: cached paints -- recreated only when R shifts >2px
    // or quantized dynamic params shift (avoids freezing level feedback
    // while eliminating per-frame RadialGradientPaint allocation).
    private RadialGradientPaint bloomPaint, rimPaint, corePaint;
    private LinearGradientPaint wirePaint;
    private double cacheR = -1, cacheCx = -1, cacheCy = -1;
    private float cacheLvl = -1, cacheTp = -1;
    // Reused shapes -- zero per-frame allocation for blits.
    private final Ellipse2D.Double bloomEllipse = new Ellipse2D.Double();
    private final Ellipse2D.Double rimEllipse = new Ellipse2D.Double();
    private final Ellipse2D.Double coreEllipse = new Ellipse2D.Double();
    private final Ellipse2D.Double ringEllipse = new Ellipse2D.Double();
    private final Ellipse2D.Double dotEllipse = new Ellipse2D.Double();
    private final Ellipse2D.Double haloEllipse = new Ellipse2D.Double();
    private final Rectangle2D.Double dustRect = new Rectangle2D.Double();
    private final RoundRectangle2D.Float badgeRect = new RoundRectangle2D.Float();
    private final Arc2D.Double accentArc = new Arc2D.Double();
    private static final Font BADGE_FONT = new Font(Font.MONOSPACED, Font.BOLD, 10);
    private static final BasicStroke BADGE_STROKE = new BasicStroke(1f);
    private static final BasicStroke ACCENT_STROKE = new BasicStroke(2f,
            BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);

    private final float[] px = new float[COUNT];
    private final float[] py = new float[COUNT];
    private final float[] pz = new float[COUNT];
    private final Path2D.Float[] buckets = new Path2D.Float[BUCKETS];
    private final Path2D.Float frontOrbit = new Path2D.Float();
    private final Path2D.Float backOrbit  = new Path2D.Float();

    private static final int DUST_N = 320;
    private final double[] dth = new double[DUST_N];
    private final double[] dph = new double[DUST_N];
    private final double[] drr = new double[DUST_N];
    private final double[] dsp = new double[DUST_N];
    private final double[] dsz = new double[DUST_N];
    private final double[] dal = new double[DUST_N];

    private static final double[][] ORBITS = {
        {1.18,  1.15,  0.22,  1.0, 0.54, 1.00},
        {1.36, -0.70,  1.30, -1.7, 0.38, 0.90},
        {1.15,  0.35, -2.05,  2.4, 0.62, 1.20}
    };
    private static final double TILT  = -0.34;
    private static final double PERSP = 5.0;

    OrbPanel(S s) {
        this.s = s;
        setOpaque(false);
        for (int i = 0; i < BUCKETS; i++) buckets[i] = new Path2D.Float();
        Random rnd = new Random(20240817L);
        for (int k = 0; k < DUST_N; k++) {
            double u = rnd.nextDouble() * 2 - 1;
            dth[k] = Math.acos(u);
            dph[k] = rnd.nextDouble() * Math.PI * 2;
            drr[k] = 1.06 + rnd.nextDouble() * 0.46;
            dsp[k] = 0.10 + rnd.nextDouble() * 0.40;
            dsz[k] = 0.60 + rnd.nextDouble() * 1.00;
            dal[k] = 0.10 + rnd.nextDouble() * 0.55;
        }
    }

    private static double surfaceNoise(double theta, double phi, double t) {
        double n = 0;
        n += Math.sin(theta * 3.1 - t * 0.90) * Math.cos(phi * 2.4 + t * 0.55) * 0.54;
        n += Math.sin(phi * 3.7 + t * 1.15) * Math.sin(theta * 2.2 - t * 0.40) * 0.40;
        n += Math.sin(theta * 5.4 + phi * 2.1 - t * 1.50) * 0.25;
        n += Math.cos(phi * 6.2 - theta * 4.1 + t * 1.90) * 0.15;
        n += Math.sin(theta * 8.3 + t * 2.40) * 0.08;
        return n * 0.70;
    }

    private int bucketOf(float z) {
        int b = (int) (((z + 1) * 0.5) * BUCKETS);
        if (b < 0) b = 0;
        else if (b >= BUCKETS) b = BUCKETS - 1;
        return b;
    }

    // Reused strokes -- avoids per-frame BasicStroke allocation.
    private static final BasicStroke RING_STROKE = new BasicStroke(1.2f);
    private static final BasicStroke GLOW_STROKE = new BasicStroke(3.6f,
            BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);
    private static final BasicStroke WIRE_STROKE = new BasicStroke(0.90f,
            BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);

    private void ensureCachedPaints(double cx, double cy, double R,
                                    float lvl, float tp) {
        boolean stale = bloomPaint == null || rimPaint == null || corePaint == null || wirePaint == null
                || Math.abs(R - cacheR) > 2.0
                || Math.abs(cx - cacheCx) > 2.0 || Math.abs(cy - cacheCy) > 2.0
                || Math.abs(lvl - cacheLvl) > 0.05f || Math.abs(tp - cacheTp) > 0.05f;
        if (!stale) return;
        double bloomR = R * 2.05;
        bloomPaint = new RadialGradientPaint(
            new Point2D.Double(cx, cy), (float) bloomR,
            new float[]{0f, 0.44f, 1f},
            new Color[]{
                new Color(110, 75, 255, Theme.clamp255(255 * (0.085 + lvl * 0.28 + tp * 0.13))),
                new Color(180, 70, 255, Theme.clamp255(255 * (0.042 + lvl * 0.18 + tp * 0.06))),
                new Color(0, 0, 0, 0)});
        double rimR = R * 1.42;
        rimPaint = new RadialGradientPaint(
            new Point2D.Double(cx, cy), (float) rimR,
            new float[]{0f, 0.5915f, 0.7304f, 0.8611f, 1f},
            new Color[]{
                new Color(0, 0, 0, 0),
                new Color(0, 0, 0, 0),
                new Color(130, 90, 255, Theme.clamp255(255 * (0.085 + lvl * 0.22 + tp * 0.07))),
                new Color(255, 80, 215, Theme.clamp255(255 * (0.042 + lvl * 0.13))),
                new Color(0, 0, 0, 0)});
        corePaint = new RadialGradientPaint(
            new Point2D.Double(cx - R * 0.10, cy - R * 0.12), (float) (R * 1.02),
            new float[]{0f, 0.48f, 1f},
            new Color[]{
                new Color(160, 120, 255, Theme.clamp255(255 * (0.10 + lvl * 0.25 + tp * 0.16))),
                new Color(90, 60, 210, Theme.clamp255(255 * (0.045 + lvl * 0.13 + tp * 0.05))),
                new Color(0, 0, 0, 0)});
        Color[] pal = Theme.palette(tp);
        // Copy palette: Theme.palette allocates a fresh array; LinearGradientPaint
        // holds the reference, so cache the paint and reuse until tp/R shifts.
        wirePaint = new LinearGradientPaint(
            new Point2D.Double(cx - R * 1.12, cy - R * 1.12),
            new Point2D.Double(cx + R * 1.12, cy + R * 1.12),
            Theme.PAL_FR, pal);
        cacheR = R; cacheCx = cx; cacheCy = cy; cacheLvl = lvl; cacheTp = tp;
    }

    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

        int w = getWidth(), h = getHeight();
        if (w < 8 || h < 8) { g2.dispose(); return; }

        // Kinetic morph: the sphere scales naturally with the window -- from
        // ~200px expanded down to ~45px in the 150px corner companion.
        boolean mini = !siriMode && (s.morphProgress > 0.5f || s.companionMode || s.companionDone);
        double cx = w / 2.0, cy = h / 2.0;
        double R = Math.min(w * 0.30, h * 0.40);
        R = Math.max(38, Math.min(R, 262));
        // Siri wake overlay: the sphere blooms out of a single luminous point.
        float act = activation;
        if (act <= 0.004f) { g2.dispose(); return; }
        R *= 0.16 + 0.84 * act;
        if (mini) cy -= 6; // leave room for the step micro-badge pill

        float  rawLvl = s.level;
        // Companion working state stays energetic even while silent.
        float  lvl = (mini && !s.companionDone) ? Math.max(rawLvl, 0.55f) : rawLvl;
        float  tp  = Math.max(0f, Math.min(1f, s.thinkPhase));
        double t   = s.noiseT;
        double rotY = s.rotY;
        boolean micOn = s.micActive && !mini;

        if (micOn && tp < 0.5f) {
            Color rc = Theme.mix(new Color(168, 110, 255), new Color(120, 180, 255), tp);
            Color ringColBase = rc;
            for (int k = 0; k < 3; k++) {
                double ph = ((s.ringTime * 0.38 + k / 3.0) % 1.0);
                double ringR = R * (1.0 + ph * 0.85);
                float a = (float) ((1 - ph) * 0.55) * act;
                if (a < 0.02f) continue;
                g2.setColor(new Color(ringColBase.getRed(), ringColBase.getGreen(),
                        ringColBase.getBlue(), (int)(a * 255)));
                g2.setStroke(RING_STROKE);
                ringEllipse.setFrame(cx - ringR, cy - ringR, ringR * 2, ringR * 2);
                g2.draw(ringEllipse);
            }
        }

        // Cached gradients: rebuilt only on significant R shift (>2px) or
        // quantized level/think change -- zero per-frame RadialGradientPaint churn.
        ensureCachedPaints(cx, cy, R, lvl, tp);
        Composite baseComp = g2.getComposite();
        if (act < 0.999f) g2.setComposite(AlphaComposite.getInstance(
                AlphaComposite.SRC_OVER, act));
        double bloomR = R * 2.05;
        g2.setPaint(bloomPaint);
        bloomEllipse.setFrame(cx - bloomR, cy - bloomR, bloomR * 2, bloomR * 2);
        g2.fill(bloomEllipse);

        double rimR = R * 1.42;
        g2.setPaint(rimPaint);
        rimEllipse.setFrame(cx - rimR, cy - rimR, rimR * 2, rimR * 2);
        g2.fill(rimEllipse);

        g2.setPaint(corePaint);
        coreEllipse.setFrame(cx - R * 1.02, cy - R * 1.02, R * 2.04, R * 2.04);
        g2.fill(coreEllipse);
        g2.setComposite(baseComp);

        double cosY = Math.cos(rotY), sinY = Math.sin(rotY);
        double tiltNow = TILT + Math.sin(t * 0.33) * 0.055;
        double cosT = Math.cos(tiltNow), sinT = Math.sin(tiltNow);

        double amp = 0.06 + lvl * 0.35;
        double breath = tp * 0.05 * Math.sin(t * 2.9 + 0.4);
        double scanY = Math.sin(t * 0.75) * 0.72;
        double scanAmp = tp * 0.10;

        for (int i = 0; i <= LATN; i++) {
            double theta = (i / (double) LATN) * Math.PI;
            double sinTh = Math.sin(theta), cosTh = Math.cos(theta);
            int base = i * STRIDE;
            double scanG = 0;
            if (scanAmp > 0.001) {
                double d = cosTh - scanY;
                scanG = Math.exp(-d * d * 30) * scanAmp;
            }
            double rowBreath = breath + scanG;
            for (int j = 0; j <= LONN; j++) {
                double phi = (j / (double) LONN) * Math.PI * 2;
                double r = 1 + amp * surfaceNoise(theta, phi, t)
                             + Math.sin(t * 0.75) * 0.010 + rowBreath;
                if (lvl > 0.01) {
                    r += lvl * 0.10 * Math.sin(theta * 5.5 - t * 3.4);
                    r += lvl * 0.06 * Math.sin(phi * 6.2 + t * 4.1);
                }
                if (tp > 0.02) r += tp * 0.020 * Math.sin(theta * 7.0 - phi * 2.0 + t * 2.1);
                double x0 = r * sinTh * Math.cos(phi);
                double y0 = r * cosTh;
                double z0 = r * sinTh * Math.sin(phi);
                double x1 =  x0 * cosY - z0 * sinY;
                double z1 =  x0 * sinY + z0 * cosY;
                double y1 =  y0 * cosT - z1 * sinT;
                double z2 =  y0 * sinT + z1 * cosT;
                double f = PERSP / (PERSP - z2);
                int id = base + j;
                px[id] = (float)(cx + x1 * R * f);
                py[id] = (float)(cy + y1 * R * f);
                pz[id] = (float) z2;
            }
        }

        for (int i = 0; i < BUCKETS; i++) buckets[i].reset();
        for (int i = 1; i < LATN; i++) {
            int base = i * STRIDE;
            for (int j = 0; j < LONN; j++) {
                int a = base + j, b = a + 1;
                int k = bucketOf((pz[a] + pz[b]) * 0.5f);
                buckets[k].moveTo(px[a], py[a]);
                buckets[k].lineTo(px[b], py[b]);
            }
        }
        for (int j = 0; j < LONN; j++) {
            for (int i = 0; i < LATN; i++) {
                int a = i * STRIDE + j, b = a + STRIDE;
                int k = bucketOf((pz[a] + pz[b]) * 0.5f);
                buckets[k].moveTo(px[a], py[a]);
                buckets[k].lineTo(px[b], py[b]);
            }
        }

        // Reuse cached wire gradient (rebuilt in ensureCachedPaints).
        LinearGradientPaint lg = wirePaint;
        g2.setPaint(lg);

        Composite oldComp = g2.getComposite();
        float glowA = Math.min(1f, 0.060f + lvl * 0.10f + tp * 0.070f) * act;
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, glowA));
        g2.setStroke(GLOW_STROKE);
        g2.draw(buckets[BUCKETS - 1]);
        g2.draw(buckets[BUCKETS - 2]);

        g2.setStroke(WIRE_STROKE);
        for (int b = 0; b < BUCKETS; b++) {
            float a = Math.min(1f, BUCKET_ALPHA[b] * (1f + tp * 0.22f)) * act;
            g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, a));
            g2.draw(buckets[b]);
        }
        g2.setComposite(oldComp);

        if (tp > 0.008f) {
            g2.setPaint(lg);
            for (int k = 0; k < ORBITS.length; k++) {
                double[] o = ORBITS[k];
                double rr = 1 + (o[0] - 1) * tp;
                double sp = s.thinkTime * o[3];
                drawOrbit(g2, cx, cy, R, rr, o[1], o[2], sp, o[4] * tp * act, (float) o[5], lg);
                drawRunner(g2, cx, cy, R, rr, o[1], o[2],
                           sp + s.thinkTime * 1.9 + k * 2.1, o[4] * tp * 0.95 * act, lg);
            }
        }

        double dustBoost = 1 + lvl * 1.15 + tp * 0.30;
        double dustPull  = 1 - tp * 0.34;
        double dustSpin  = 0.34 + tp * 1.25;

        for (int k = 0; k < DUST_N; k++) {
            double ph = dph[k] + t * dsp[k] * dustSpin;
            double rr = 1 + (drr[k] - 1) * dustPull;
            double sinTh = Math.sin(dth[k]);
            double x0 = rr * sinTh * Math.cos(ph);
            double y0 = rr * Math.cos(dth[k]);
            double z0 = rr * sinTh * Math.sin(ph);
            double x1 =  x0 * cosY - z0 * sinY;
            double z1 =  x0 * sinY + z0 * cosY;
            double y1 =  y0 * cosT - z1 * sinT;
            double z2 =  y0 * sinT + z1 * cosT;
            double f = PERSP / (PERSP - z2);
            double sx = cx + x1 * R * f;
            double sy = cy + y1 * R * f;
            double depth = Math.max(0, (z2 + 1) * 0.5);
            double size  = dsz[k] * (0.7 + f * 0.5) * dustBoost;
            float a = (float) Math.min(1.0,
                dal[k] * (0.18 + depth * 0.82) * (1 + tp * 0.15)) * act;
            g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, a));
            g2.setPaint(lg);
            dustRect.setRect(sx, sy, size, size);
            g2.fill(dustRect);
        }
        g2.setComposite(oldComp);
        // Mini companion: Theme-synced status chrome (badge + rim accent).
        if (mini) paintCompanionChrome(g2, w, h, cx, cy, R);
        g2.dispose();
    }

    /**
     * Companion-only overlay: completion pulse + bottom step pill + rim
     * accent arc. Strictly Theme tokens: BG #04030A, PAL_A cyan/magenta,
     * violet/cyan core glow. Reuses shapes; primitives only per frame.
     */
    private void paintCompanionChrome(Graphics2D g2, int w, int h,
                                      double cx, double cy, double R) {
        Composite prev = g2.getComposite();
        boolean done = s.companionDone;
        // Completion pulse in signature violet (Theme core-glow family).
        if (done) {
            long age = System.currentTimeMillis() - s.companionDoneTime;
            float fade = age < 700 ? (1f - age / 700f) : 0f;
            if (fade > 0.01f) {
                g2.setComposite(AlphaComposite.getInstance(
                        AlphaComposite.SRC_OVER, Math.min(1f, fade * 0.45f)));
                g2.setColor(new Color(168, 85, 247));
                int d = (int) (R * 2.6);
                g2.fillOval((int) (cx - d / 2.0), (int) (cy - d / 2.0), d, d);
                g2.setComposite(prev);
            }
        }
        // Pulsating rim accent arc: cyan -> magenta (PAL_A[0] / PAL_A[4]).
        double arcR = R * 1.12;
        double head = 90.0 - (s.ringTime * 140.0 % 360.0);
        accentArc.setArc(cx - arcR, cy - arcR, arcR * 2, arcR * 2, head, 75, Arc2D.OPEN);
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.85f));
        g2.setPaint(wirePaint);
        g2.setStroke(ACCENT_STROKE);
        g2.draw(accentArc);
        // Indicator dot riding the arc head in magenta.
        double a = Math.toRadians(head + 75);
        double dx = cx + Math.cos(a) * arcR, dy = cy - Math.sin(a) * arcR;
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.95f));
        g2.setColor(Theme.PAL_A[4]);
        g2.fillOval((int) (dx - 2.5), (int) (dy - 2.5), 5, 5);
        g2.setComposite(prev);
        String label;
        if (done) {
            label = "\u2713 Done";
        } else if (s.companionTotal > 0) {
            String act = s.companionLabel == null ? "" : s.companionLabel.trim();
            if (act.length() > 14) act = act.substring(0, 14);
            label = "\u26A1 Step " + Math.max(1, s.companionStep)
                    + "/" + s.companionTotal + (act.isEmpty() ? "" : ": " + act);
        } else {
            label = "\u25CF Working...";
        }
        g2.setFont(BADGE_FONT);
        FontMetrics fm = g2.getFontMetrics();
        int tw = fm.stringWidth(label);
        int pw = Math.min(w - 8, tw + 16);
        int ph = 18;
        int px = (w - pw) / 2;
        int py = h - ph - 6;
        badgeRect.setRoundRect(px, py, pw, ph, ph, ph);
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.72f));
        g2.setColor(new Color(6, 12, 20, 210));
        g2.fill(badgeRect);
        Color accent = done ? Theme.PAL_A[4] : Theme.PAL_A[0];
        Color ink = done ? Theme.PAL_A[4] : Theme.PAL_B[0];
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.9f));
        g2.setColor(accent);
        g2.setStroke(BADGE_STROKE);
        g2.draw(badgeRect);
        g2.setColor(ink);
        int tx = px + (pw - tw) / 2;
        int ty = py + (ph + fm.getAscent() - fm.getDescent()) / 2;
        g2.drawString(label, tx, ty);
        g2.setComposite(prev);
    }

    private void drawOrbit(Graphics2D g2, double cx, double cy, double R,
                           double rMul, double tiltX, double tiltZ,
                           double spin, double alpha, float width,
                           LinearGradientPaint lg) {
        final int N = 76;
        frontOrbit.reset();
        backOrbit.reset();
        double p0x = 0, p0y = 0, p0z = 0;
        for (int i = 0; i <= N; i++) {
            double a  = (i / (double) N) * Math.PI * 2 + spin;
            double x0 = Math.cos(a);
            double y0 = Math.sin(a);
            double y1 = y0 * Math.cos(tiltX);
            double z1 = y0 * Math.sin(tiltX);
            double x1 = x0 * Math.cos(tiltZ) - y1 * Math.sin(tiltZ);
            double y2 = x0 * Math.sin(tiltZ) + y1 * Math.cos(tiltZ);
            double f  = PERSP / (PERSP - z1);
            double sx = cx + x1 * R * f * rMul;
            double sy = cy + y2 * R * f * rMul;
            if (i == 0) { p0x = sx; p0y = sy; p0z = z1; continue; }
            double zm = (z1 + p0z) * 0.5;
            Path2D.Float p = zm > 0 ? frontOrbit : backOrbit;
            p.moveTo(p0x, p0y);
            p.lineTo(sx, sy);
            p0x = sx; p0y = sy; p0z = z1;
        }
        Composite old = g2.getComposite();
        g2.setPaint(lg);
        g2.setStroke(new BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                        (float) Math.min(1.0, alpha * 0.30)));
        g2.draw(backOrbit);
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                        (float) Math.min(1.0, alpha)));
        g2.draw(frontOrbit);
        g2.setComposite(old);
    }

    private void drawRunner(Graphics2D g2, double cx, double cy, double R,
                            double rMul, double tiltX, double tiltZ,
                            double angle, double alpha, LinearGradientPaint lg) {
        double x0 = Math.cos(angle);
        double y0 = Math.sin(angle);
        double y1 = y0 * Math.cos(tiltX);
        double z1 = y0 * Math.sin(tiltX);
        double x1 = x0 * Math.cos(tiltZ) - y1 * Math.sin(tiltZ);
        double y2 = x0 * Math.sin(tiltZ) + y1 * Math.cos(tiltZ);
        double f  = PERSP / (PERSP - z1);
        double sx = cx + x1 * R * f * rMul;
        double sy = cy + y2 * R * f * rMul;
        boolean front = z1 > 0;
        double a  = alpha * (front ? 1.0 : 0.24);
        double sz = front ? 2.4 : 1.4;
        Composite old = g2.getComposite();
        g2.setPaint(lg);
        if (front) {
            g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                            (float) Math.min(1.0, a * 0.28)));
            haloEllipse.setFrame(sx - sz * 3.4, sy - sz * 3.4, sz * 6.8, sz * 6.8);
            g2.fill(haloEllipse);
        }
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                        (float) Math.min(1.0, a)));
        dotEllipse.setFrame(sx - sz, sy - sz, sz * 2, sz * 2);
        g2.fill(dotEllipse);
        g2.setComposite(old);
    }
}

/* =============================================================== */
/*  SIRI-STYLE WAKE ACTIVATION OVERLAY                             */
/* =============================================================== */

/**
 * A transparent, focus-less JWindow that appears above the taskbar when the
 * wake word is heard. It never opens the main Proton window: it blooms out of
 * a single point (0-150 ms), expands organically (150-450 ms), materialises a
 * minimal listening pill (450-760 ms), then runs its own voice conversation
 * and peacefully dissolves back into standby.
 */
final class SiriOverlay {

    private static final int  WIN_W       = 540;
    private static final int  WIN_H       = 380;
    static final int          ORB_SIZE    = 280;
    private static final long ACT_MS      = 760L;
    private static final long DISMISS_MS  = 640L;

    private final ProtonFrame owner;
    private final S s;
    private final Brain brain;
    private final JWindow win;
    private final SiriStage stage;
    private final OrbPanel orb;
    private final javax.swing.Timer ticker;

    private volatile boolean active;
    private volatile boolean activating;
    private volatile boolean dismissing;
    private volatile boolean processing;
    private volatile int turn;
    private long t0;
    private long lastNanos;
    private long dismissT0;
    private double clock;
    private double simPhase;
    private float orbAct;
    private float uiAlpha;
    private float dismissFrom;
    private float dismissFromUi;
    private String status = "Listening...";
    private String pendingQuery;
    private MicCapture mic;

    SiriOverlay(ProtonFrame owner, S s, Brain brain) {
        this.owner = owner;
        this.s = s;
        this.brain = brain;

        win = new JWindow();
        win.setAlwaysOnTop(true);
        win.setFocusableWindowState(false);
        try { win.setAutoRequestFocus(false); } catch (Throwable ignored) {}
        try { win.setBackground(new Color(0, 0, 0, 0)); }
        catch (Throwable t) { win.setBackground(Theme.BG); }
        win.setSize(WIN_W, WIN_H);

        orb = new OrbPanel(s);
        orb.setOpaque(false);
        orb.setSiriMode(true);
        orb.setActivation(0f);
        orb.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { dismiss(); }
        });

        stage = new SiriStage(orb, this);
        win.setContentPane(stage);

        ticker = new javax.swing.Timer(15, e -> tick());
        ticker.setCoalesce(true);
        positionBottomCenter();
    }

    private void positionBottomCenter() {
        try {
            Rectangle max = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getMaximumWindowBounds();
            int x = max.x + (max.width - WIN_W) / 2;
            int y = max.y + max.height - WIN_H - 16;
            if (x < max.x) x = max.x;
            if (y < max.y) y = max.y;
            win.setLocation(x, y);
        } catch (Throwable t) {
            Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
            win.setLocation(Math.max(0, (scr.width - WIN_W) / 2),
                    Math.max(0, scr.height - WIN_H - 56));
        }
    }

    void activate(String remainder) {
        if (active) { try { win.toFront(); } catch (Throwable ignored) {} return; }
        active = true;
        activating = true;
        dismissing = false;
        processing = false;
        turn++;
        orbAct = 0f;
        uiAlpha = 0f;
        clock = 0;
        simPhase = 0;
        pendingQuery = (remainder != null && remainder.trim().length() >= 3)
                ? remainder.trim() : null;
        status = pendingQuery != null ? "One moment..." : "Listening...";
        t0 = System.nanoTime();
        lastNanos = t0;

        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.speaking = false;
        s.thinking = false;
        s.level = 0f;
        s.targetLevel = 0f;
        s.liveLevel = 0f;
        s.thinkPhase = 0f;
        owner.siriActive = true;

        orb.setActivation(0f);
        positionBottomCenter();
        win.setVisible(true);
        try { win.toFront(); } catch (Throwable ignored) {}
        ticker.restart();
        stage.repaint();
        orb.repaint();
    }

    /* ---------- read-only view for the stage ---------- */

    float activation()    { return orbAct; }
    float uiAlpha()       { return uiAlpha; }
    String statusText()   { return status; }
    double clock()        { return clock; }
    float level()         { return s.level; }
    float thinkPhase()    { return s.thinkPhase; }

    /* ---------- 60 FPS animation + state machine ---------- */

    private void tick() {
        long now = System.nanoTime();
        double dt = (now - lastNanos) / 1e9;
        lastNanos = now;
        if (dt < 0) dt = 0.016;
        if (dt > 0.05) dt = 0.05;
        clock += dt;

        // The main window usually stays hidden, so the overlay advances the
        // shared S animation clock. If the window is visible, its ticker owns it.
        if (!owner.isAnimatingForSiri()) advance(dt);

        if (dismissing) {
            double p = Math.min(1.0, (now - dismissT0) / (DISMISS_MS * 1e6));
            float e = (float) easeInOut(p);
            orbAct = dismissFrom * (1f - e);
            uiAlpha = dismissFromUi * (1f - e);
            orb.setActivation(orbAct);
            stage.repaint();
            orb.repaint();
            if (p >= 1.0) finishDismiss();
            return;
        }

        if (activating) {
            double ms = (now - t0) / 1e6;
            float a;
            if (ms < 150) {
                a = 0.06f * (float) easeOut(ms / 150.0);
                uiAlpha = 0f;
            } else if (ms < 450) {
                a = 0.06f + 0.70f * (float) easeInOut((ms - 150) / 300.0);
                uiAlpha = 0.10f * (float) easeInOut((ms - 150) / 300.0);
            } else {
                double q = Math.min(1.0, (ms - 450) / (ACT_MS - 450));
                a = 0.76f + 0.24f * (float) easeInOut(q);
                uiAlpha = 0.10f + 0.90f * (float) easeInOut(q);
            }
            if (a > orbAct) orbAct = a;
            orb.setActivation(orbAct);
            if (mic == null && pendingQuery == null && ms >= 420) beginListening();
            if (ms >= ACT_MS) {
                activating = false;
                orbAct = 1f;
                uiAlpha = 1f;
                orb.setActivation(1f);
                if (pendingQuery != null) {
                    String q = pendingQuery;
                    pendingQuery = null;
                    processText(q);
                }
            }
            stage.repaint();
            orb.repaint();
            return;
        }

        stage.repaint();
        orb.repaint();
    }

    private void advance(double dt) {
        if (s.micActive) {
            float sim = simLevel(dt);
            s.targetLevel = s.micLive ? Math.max(s.liveLevel, 0.06f + sim * 0.10f) : sim;
        } else if (s.speaking) {
            s.targetLevel = simLevel(dt) * 0.95f;
        } else {
            s.targetLevel = 0f;
        }
        float k = s.targetLevel > s.level ? 0.34f : 0.070f;
        s.level += (s.targetLevel - s.level) * k;
        if (s.level < 0.0005f) s.level = 0f;

        float tp = s.thinking ? 1f : 0f;
        float rate = s.thinking ? 1.9f : 2.6f;
        s.thinkPhase += (tp - s.thinkPhase) * Math.min(1f, (float) (dt * rate));
        if (Math.abs(s.thinkPhase - tp) < 0.002f) s.thinkPhase = tp;
        if (s.thinking) s.thinkTime += dt;

        s.noiseT += dt * (0.80 + s.level * 2.6 + s.thinkPhase * 0.45);
        s.rotY += dt * (0.14 + s.level * 0.62) * (1 - s.thinkPhase * 0.72);
        s.ringTime += dt;
    }

    private float simLevel(double dt) {
        simPhase += dt;
        double a = Math.abs(Math.sin(simPhase * 2.1));
        double b = Math.abs(Math.sin(simPhase * 5.7 + 1.3));
        double c = Math.abs(Math.sin(simPhase * 11.3 + 0.7));
        float v = (float) ((0.12 + a * 0.30 + b * 0.12 + c * 0.05)
                * (0.62 + Math.random() * 0.38));
        if (v < 0.08f) v = 0.08f;
        if (v > 1f) v = 1f;
        return v;
    }

    /* ---------- voice loop: listen -> think -> speak -> listen ---------- */

    private void beginListening() {
        if (!active || dismissing || mic != null) return;
        final int g = ++turn;

        s.micActive = true;
        s.micLive = false;
        s.micHeard = false;
        s.micStart = System.currentTimeMillis();
        s.micLastData = 0L;
        s.liveLevel = 0f;
        s.targetLevel = 0.65f;
        s.speaking = false;
        s.thinking = false;
        status = "Listening...";

        final MicCapture mc = new MicCapture(s, new MicListener() {
            public void onSpeechEnd(MicCapture src) {
                SwingUtilities.invokeLater(() -> endListening(src, g));
            }
            public void onNoSpeech(MicCapture src) {
                SwingUtilities.invokeLater(() -> {
                    if (!active || dismissing || g != turn) return;
                    mic = null;
                    s.micActive = false;
                    s.micLive = false;
                    s.micHeard = false;
                    s.targetLevel = 0f;
                    dismiss();
                });
            }
            public void onFail(MicCapture src) {
                SwingUtilities.invokeLater(() -> {
                    if (!active || dismissing || g != turn) return;
                    mic = null;
                    s.micActive = false;
                    s.micLive = false;
                    s.micHeard = false;
                    s.targetLevel = 0f;
                    dismiss();
                });
            }
        });
        mic = mc;
        mc.start();
    }

    private void endListening(final MicCapture src, final int g) {
        if (!active || dismissing || g != turn || src != mic) return;
        mic = null;
        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        processing = true;
        status = "One moment...";

        new Thread(() -> {
            byte[] wav = null;
            try { wav = src.stopAndGetAudio(); } catch (Throwable ignored) {}
            try { src.stopCapture(); } catch (Throwable ignored) {}
            String text = null;
            if (!brain.hasGoogle()) {
                SwingUtilities.invokeLater(() -> {
                    if (!active || dismissing || g != turn) return;
                    processing = false;
                    status = "Add a free Google key in Settings";
                });
                return;
            }
            if (wav != null && wav.length > 6000) {
                try { text = brain.transcribe(wav); } catch (Throwable ignored) {}
            }
            final String q = text == null ? "" : text.trim();
            SwingUtilities.invokeLater(() -> {
                if (!active || dismissing || g != turn) return;
                if (q.length() < 2) {
                    processing = false;
                    beginListening();
                    return;
                }
                processText(q);
            });
        }, "siri-stt").start();
    }

    private void processText(final String q) {
        if (!active || dismissing) return;
        final int g = ++turn;
        processing = true;
        s.thinking = true;
        s.thinkTime = 0;
        s.speaking = false;
        s.micActive = false;
        status = "Thinking...";
        Brain.refreshContextAsync();

        brain.earlySpeaker = spoken -> {
            if (!active || dismissing) return;
            final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                brain.speak(spoken, () -> {
                    if (!done.get()) s.speaking = true;
                    SwingUtilities.invokeLater(() -> {
                        if (active && !dismissing && !done.get()) {
                            s.thinking = false;
                            s.speaking = true;
                            status = "Speaking...";
                        }
                    });
                });
            } finally {
                done.set(true);
                SwingUtilities.invokeLater(() -> {
                    if (active && !dismissing) {
                        s.speaking = false;
                        if (processing) {
                            s.thinking = true;
                            status = "Thinking...";
                        }
                    }
                });
            }
        };

        new Thread(() -> {
            String reply;
            try {
                reply = brain.process(q);
                if (reply == null || reply.trim().isEmpty()) reply = "done.";
            } catch (Throwable t) {
                reply = "Sorry, I ran into a problem.";
            }
            if (!active || dismissing || g != turn) return;

            String toSay;
            try { toSay = brain.remainingSpeech(reply); }
            catch (Throwable t) { toSay = reply; }
            // null = everything was already spoken as an early acknowledgement.
            final String say = toSay == null ? "" : toSay.trim();

            if (!say.isEmpty()) {
                final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
                try {
                    brain.speak(say, () -> {
                        if (!done.get()) s.speaking = true;
                        SwingUtilities.invokeLater(() -> {
                            if (active && !dismissing && g == turn && !done.get()) {
                                s.thinking = false;
                                s.speaking = true;
                                status = "Speaking...";
                            }
                        });
                    });
                } catch (Throwable ignored) {}
                finally {
                    done.set(true);
                    s.speaking = false;
                }
            }

            SwingUtilities.invokeLater(() -> {
                if (!active || dismissing || g != turn) return;
                s.thinking = false;
                s.speaking = false;
                processing = false;
                if (isFarewell(q)) { dismiss(); return; }
                s.targetLevel = 0f;
                status = "Listening...";
                scheduleListen(g, 420);
            });
        }, "siri-brain").start();
    }

    private void scheduleListen(final int g, long delayMs) {
        new Thread(() -> {
            try { Thread.sleep(delayMs); } catch (InterruptedException ignored) { return; }
            SwingUtilities.invokeLater(() -> {
                if (!active || dismissing || g != turn) return;
                if (processing || s.speaking || s.thinking) return;
                beginListening();
            });
        }, "siri-rearm").start();
    }

    /* ---------- dismissal ---------- */

    void dismiss() {
        if (!active || dismissing) return;
        dismissing = true;
        dismissT0 = System.nanoTime();
        dismissFrom = Math.max(orbAct, 0.05f);
        dismissFromUi = uiAlpha;
        turn++;

        MicCapture m = mic;
        mic = null;
        if (m != null) { try { m.stopCapture(); } catch (Throwable ignored) {} }

        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        s.speaking = false;
        s.thinking = false;
        processing = false;
        status = "Standing by";
    }

    private void finishDismiss() {
        ticker.stop();
        try { win.setVisible(false); } catch (Throwable ignored) {}
        active = false;
        dismissing = false;
        activating = false;
        processing = false;
        orbAct = 0f;
        uiAlpha = 0f;
        orb.setActivation(0f);

        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.speaking = false;
        s.thinking = false;
        s.level = 0f;
        s.targetLevel = 0f;
        s.thinkPhase = 0f;
        brain.earlySpeaker = null;
        owner.onSiriFinished();
    }

    void disposeOverlay() {
        try { ticker.stop(); } catch (Throwable ignored) {}
        MicCapture m = mic;
        mic = null;
        if (m != null) { try { m.stopCapture(); } catch (Throwable ignored) {} }
        try { win.dispose(); } catch (Throwable ignored) {}
        active = false;
        dismissing = false;
        owner.siriActive = false;
    }

    /* ---------- helpers ---------- */

    private static double easeInOut(double t) {
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        return t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2;
    }

    private static double easeOut(double t) {
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        double u = 1 - t;
        return 1 - u * u * u;
    }

    private static boolean isFarewell(String q) {
        if (q == null) return false;
        String t = q.toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", " ")
                .replaceAll("\\s+", " ").trim();
        return t.matches("(bye|goodbye|good bye|that s all|thats all|that is all|"
                + "thank you|thanks|no thanks|never mind|nevermind|stop|stop listening|"
                + "go to sleep|sleep now|standby|stand by|you can go|dismiss|close)");
    }
}

@SuppressWarnings("serial")
class SiriStage extends JPanel {

    private final OrbPanel orb;
    private final SiriOverlay owner;

    private final double[] aAng = new double[72];
    private final double[] aRad = new double[72];
    private final double[] aSpd = new double[72];
    private final double[] aSz  = new double[72];
    private final double[] aPh  = new double[72];

    private final Ellipse2D.Double dot = new Ellipse2D.Double();
    private final Ellipse2D.Double glow = new Ellipse2D.Double();
    private final RoundRectangle2D.Float pill = new RoundRectangle2D.Float();
    private final RoundRectangle2D.Float bar = new RoundRectangle2D.Float();
    private final BasicStroke hairline = new BasicStroke(1f);

    SiriStage(OrbPanel orb, SiriOverlay owner) {
        this.orb = orb;
        this.owner = owner;
        setOpaque(false);
        setLayout(null);
        add(orb);
        Random rnd = new Random(0x51B1L);
        for (int i = 0; i < aAng.length; i++) {
            aAng[i] = rnd.nextDouble() * Math.PI * 2;
            aRad[i] = 0.55 + rnd.nextDouble() * 0.85;
            aSpd[i] = 0.25 + rnd.nextDouble() * 0.90;
            aSz[i]  = 0.70 + rnd.nextDouble() * 1.80;
            aPh[i]  = rnd.nextDouble();
        }
    }

    public void doLayout() {
        int w = getWidth(), h = getHeight();
        int size = Math.min(SiriOverlay.ORB_SIZE, Math.min(w - 40, (int) (h * 0.74)));
        if (size < 40) size = 40;
        orb.setBounds((w - size) / 2, 16, size, size);
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

        int w = getWidth(), h = getHeight();
        if (w < 10 || h < 10) { g2.dispose(); return; }

        float act = owner.activation();
        float ui  = owner.uiAlpha();
        if (act <= 0.003f && ui <= 0.003f) { g2.dispose(); return; }

        Rectangle ob = orb.getBounds();
        double cx = ob.x + ob.width / 2.0;
        double cy = ob.y + ob.height / 2.0;
        double base = Math.min(w, h) * 0.5;
        double t = owner.clock();

        float breathe = (float) (0.5 + 0.5 * Math.sin(t * 1.55));
        Color warm = Theme.mix(new Color(0x6A5BFF), new Color(0xFF5BD6), 0.35f + 0.30f * breathe);
        Color cool = Theme.mix(new Color(0x5AD7FF), new Color(0x8F5BFF),
                0.5f + 0.15f * (float) Math.sin(t * 0.7));

        // Layered ambient bloom: soft, wide, and darker near the edges.
        double gr = base * (0.42 + 0.28 * act);
        RadialGradientPaint rg1 = new RadialGradientPaint(
                new Point2D.Double(cx, cy), (float) gr,
                new float[]{0f, 0.42f, 1f},
                new Color[]{
                        new Color(warm.getRed(), warm.getGreen(), warm.getBlue(),
                                Theme.clamp255(255 * 0.17f * act)),
                        new Color(warm.getRed(), warm.getGreen(), warm.getBlue(),
                                Theme.clamp255(255 * 0.070f * act)),
                        new Color(0, 0, 0, 0)});
        g2.setPaint(rg1);
        glow.setFrame(cx - gr, cy - gr, gr * 2, gr * 2);
        g2.fill(glow);

        double ir = base * (0.22 + 0.26 * act);
        RadialGradientPaint rg2 = new RadialGradientPaint(
                new Point2D.Double(cx, cy), (float) ir,
                new float[]{0f, 0.52f, 1f},
                new Color[]{
                        new Color(cool.getRed(), cool.getGreen(), cool.getBlue(),
                                Theme.clamp255(255 * 0.13f * act)),
                        new Color(cool.getRed(), cool.getGreen(), cool.getBlue(),
                                Theme.clamp255(255 * 0.050f * act)),
                        new Color(0, 0, 0, 0)});
        g2.setPaint(rg2);
        glow.setFrame(cx - ir, cy - ir, ir * 2, ir * 2);
        g2.fill(glow);

        // Awakening particles: emerge from the point, drift outward, then fade.
        Color spark = Theme.mix(cool, Color.WHITE, 0.35f);
        for (int i = 0; i < aAng.length; i++) {
            double life = (t * 0.55 * aSpd[i] + aPh[i]) % 1.0;
            double r = (8 + life * (70 + 130 * act)) * aRad[i];
            double ang = aAng[i] + Math.sin(t * 0.6 + i) * 0.35 + life * 0.8;
            double x = cx + Math.cos(ang) * r;
            double y = cy + Math.sin(ang) * r * 0.62 - life * 24.0;
            float a = (float) ((1 - life) * (0.08 + act * 0.30)
                    * Math.min(1.0, aSz[i]));
            if (a <= 0.01f) continue;
            g2.setColor(new Color(spark.getRed(), spark.getGreen(), spark.getBlue(),
                    Theme.clamp255(255 * a)));
            double sz = aSz[i] * (0.9 + act * 1.4);
            dot.setFrame(x - sz / 2, y - sz / 2, sz, sz);
            g2.fill(dot);
        }

        if (ui > 0.01f) paintStatus(g2, w, h, ui, t);
        g2.dispose();
    }

    private void paintStatus(Graphics2D g2, int w, int h, float ui, double t) {
        String label = owner.statusText();
        Font f = Fnt.get(Font.PLAIN, 13f);
        g2.setFont(f);
        FontMetrics fm = g2.getFontMetrics();
        int tw = fm.stringWidth(label);
        int ph = 34;
        int pw = tw + 18 + 16 + 30;
        int px = (w - pw) / 2;
        int py = h - ph - 20;

        pill.setRoundRect(px, py, pw, ph, ph, ph);
        g2.setColor(new Color(8, 8, 14, Theme.clamp255(180 * ui)));
        g2.fill(pill);
        g2.setColor(new Color(255, 255, 255, Theme.clamp255(26 * ui)));
        g2.setStroke(hairline);
        g2.draw(pill);

        // Tiny living waveform: the listening indicator.
        int bx = px + 17;
        int midY = py + ph / 2;
        float lvl = owner.level();
        float tp = owner.thinkPhase();
        for (int k = 0; k < 3; k++) {
            double amp;
            if (label.startsWith("Thinking")) {
                amp = 0.45 + 0.28 * Math.sin(t * 2.4 + k * 1.4);
            } else if (label.startsWith("Speaking")) {
                amp = 0.38 + 0.56 * lvl;
            } else if (label.startsWith("Listening")) {
                amp = 0.28 + 0.72 * lvl;
            } else {
                amp = 0.22 + tp * 0.30;
            }
            if (amp < 0.05) amp = 0.05;
            float bh = (float) (4 + Math.abs(Math.sin(t * 4.2 + k * 1.6)) * 11 * amp);
            if (bh > 18) bh = 18;
            bar.setRoundRect(bx + k * 5, midY - bh / 2f, 2.6f, bh, 2.6f, 2.6f);
            float ba = 0.55f + 0.45f * (float) Math.sin(t * 3.1 + k);
            g2.setColor(new Color(158, 150, 255, Theme.clamp255(255 * ba * ui)));
            g2.fill(bar);
        }

        Color ink = Theme.mix(new Color(0xC9C3FF), new Color(0xB8ECFF),
                (float) (0.5 + 0.5 * Math.sin(t * 0.8)));
        g2.setColor(new Color(ink.getRed(), ink.getGreen(), ink.getBlue(),
                Theme.clamp255(238 * ui)));
        int tx = bx + 22;
        int ty = py + (ph + fm.getAscent() - fm.getDescent()) / 2;
        g2.drawString(label, tx, ty);
    }
}

/* =============================================================== */
/*  PROTON IDE -- Standalone obsidian liquid-glass mini-IDE.       */
/*  Features syntax highlighting, custom dark scrollbars, live     */
/*  +/- gutter diffs, compile/run/stdin console & async debugging. */
/* =============================================================== */

@SuppressWarnings("serial")
class ProtonIDE extends JFrame {

    private static final Color WIN_BG   = new Color(0x070612);
    private static final Color HDR_BG   = new Color(0x0B0A1A);
    private static final Color ED_BG    = new Color(0x0A0916);
    private static final Color GUT_BG   = new Color(0x080712);
    private static final Color CON_HDR  = new Color(0x0D0B1C);
    private static final Color CON_BG   = new Color(0x06050E);
    private static final Color STAT_BG  = new Color(0x080714);
    private static final Color DIV_BG   = new Color(0x141226);

    private static final Color LINE     = new Color(255, 255, 255, 18);
    private static final Color TEXT     = new Color(0xE2E8F0);
    private static final Color MUTED    = new Color(0x64748B);
    private static final Color ACCENT   = new Color(0x38BDF8);
    private static final Color VIOLET   = new Color(0x8B5CF6);
    private static final Color ADD_FG   = new Color(0x86EFAC);
    private static final Color DEL_FG   = new Color(0xFCA5A5);
    private static final Color ADD_BG   = new Color(34, 197, 94, 46);
    private static final Color DEL_BG   = new Color(239, 68, 68, 46);
    static final Color OK  = new Color(0x34D399);
    static final Color ERR = new Color(0xFB7185);

    private static final Set<String> COMPILED_EXTS = new HashSet<>(Arrays.asList(
            "java", "c", "cpp", "cc", "cs", "go", "rs", "kt", "ts"));

    static final String MONO;
    static {
        String pick = Font.MONOSPACED;
        try {
            List<String> avail = Arrays.asList(
                    GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames());
            for (String c : new String[]{"JetBrains Mono", "Cascadia Mono", "Consolas",
                    "Cascadia Code", "Fira Code", "Courier New"}) {
                if (avail.contains(c)) { pick = c; break; }
            }
        } catch (Throwable ignored) {}
        MONO = pick;
    }

    private final CodePane code = new CodePane();
    private final LineNumberGutter gutter = new LineNumberGutter();
    private final JScrollPane scroll;
    private final JTextPane consolePane = new JTextPane();
    private final JScrollPane consoleScroll;
    private final JTextField stdinField = new StdinField();

    private final FileTabPill fileTab = new FileTabPill("Main.java");
    private final LangPill langPill = new LangPill("JAVA");
    private final StatusPill statusPill = new StatusPill("READY", new Color(0x94A3B8));
    private final JLabel footerMetaLbl = new JLabel("1 line \u00B7 JAVA \u00B7 UTF-8");

    private final IdePill copyBtn;
    private final IdePill saveAsBtn;
    private final IdePill compileBtn;
    private final IdePill runBtn;
    private final IdePill debugBtn;
    private final IdePill acceptDiffBtn;
    private final IdePill clearOutBtn;
    private final CloseCircleBtn closeBtn;
    private final JPanel toolsRight;

    private javax.swing.Timer reveal;
    private javax.swing.Timer highlightTimer;
    private javax.swing.Timer copyTimer;
    private javax.swing.Timer saveTimer;
    private String[] revealLines;
    private int revealAt;

    private volatile boolean updatingDoc = false;
    private volatile boolean diffMode = false;
    private volatile String fullCode = "";
    private volatile String activeFileName = "Main.java";
    private volatile String activeLang = "java";
    private volatile File activeFile;
    private volatile String lastErrorOutput = "";
    private volatile Process activeProc;
    private volatile boolean compiledOk = false;
    private volatile long lastCompiledStamp = 0L;
    private volatile Brain debugBrain;
    private volatile java.util.function.Consumer<Boolean> thinkingHook;

    ProtonIDE() {
        super(main.APP_NAME + " IDE");
        setUndecorated(true);
        setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
        try { setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) { setBackground(WIN_BG); }
        setSize(780, 560);
        setMinimumSize(new Dimension(640, 440));
        try { setIconImages(BrandLogo.getWindowIcons()); } catch (Throwable ignored) {}
        setFocusableWindowState(true);
        setAutoRequestFocus(true);

        JPanel root = new JPanel(new BorderLayout()) {
            @Override public void paint(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D clipShape = new RoundRectangle2D.Float(1f, 1f, w - 2f, h - 2f, 17, 17);
                Shape oldClip = g2.getClip();
                g2.setClip(clipShape);
                super.paint(g2);
                g2.setClip(oldClip);
                g2.setColor(new Color(255, 255, 255, 31));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 18, 18));
                g2.dispose();
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                int w = getWidth(), h = getHeight();
                g2.setColor(WIN_BG);
                g2.fillRect(0, 0, w, h);
                g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 16),
                        0, 48, new Color(255, 255, 255, 0)));
                g2.fillRect(0, 0, w, 48);
                g2.dispose();
            }
        };
        root.setOpaque(false);

        // ---- Top 48px Draggable Obsidian Header Bar ----
        JPanel head = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(HDR_BG);
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 10),
                        0, getHeight(), new Color(255, 255, 255, 0)));
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(LINE);
                g2.drawLine(0, getHeight() - 1, getWidth(), getHeight() - 1);
                g2.dispose();
            }
        };
        head.setOpaque(false);
        head.setPreferredSize(new Dimension(100, 48));
        head.setBorder(new EmptyBorder(9, 12, 9, 10));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 7, 0));
        left.setOpaque(false);
        JComponent logoIcon = new JComponent() {
            { setPreferredSize(new Dimension(22, 28)); setMinimumSize(new Dimension(22, 28)); }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                BrandLogo.drawSharp(g2, 1, (getHeight() - 20) / 2, 20);
                g2.dispose();
            }
        };
        left.add(logoIcon);
        left.add(fileTab);
        left.add(langPill);

        toolsRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        toolsRight.setOpaque(false);

        copyBtn = new IdePill("Copy", IdePill.GLASS);
        saveAsBtn = new IdePill("Save As", IdePill.GLASS);
        compileBtn = new IdePill("Compile", IdePill.CYAN);
        runBtn = new IdePill("Run", IdePill.PRIMARY);
        debugBtn = new IdePill("Debug", IdePill.VIOLET);
        acceptDiffBtn = new IdePill("Accept Diff", IdePill.CYAN);
        acceptDiffBtn.setVisible(false);
        closeBtn = new CloseCircleBtn();

        copyBtn.addActionListener(e -> copyAction());
        saveAsBtn.addActionListener(e -> saveAsAction());
        compileBtn.addActionListener(e -> compileAction());
        runBtn.addActionListener(e -> runOrStopAction());
        debugBtn.addActionListener(e -> debugAction());
        acceptDiffBtn.addActionListener(e -> acceptDiffAction());
        closeBtn.addActionListener(e -> closeIde());

        JComponent divider = new JComponent() {
            { setPreferredSize(new Dimension(5, 28)); }
            @Override protected void paintComponent(Graphics g) {
                g.setColor(new Color(255, 255, 255, 26));
                int cy = getHeight() / 2;
                g.drawLine(2, cy - 8, 2, cy + 8);
            }
        };

        toolsRight.add(copyBtn);
        toolsRight.add(saveAsBtn);
        toolsRight.add(divider);
        toolsRight.add(compileBtn);
        toolsRight.add(runBtn);
        toolsRight.add(debugBtn);
        toolsRight.add(acceptDiffBtn);
        toolsRight.add(Box.createHorizontalStrut(2));
        toolsRight.add(closeBtn);

        head.add(left, BorderLayout.WEST);
        head.add(toolsRight, BorderLayout.EAST);

        // Smooth header drag anywhere on the header bar / left filename strip
        MouseAdapter dragger = new MouseAdapter() {
            private final Point drag = new Point();
            @Override public void mousePressed(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e)) {
                    Point sp = SwingUtilities.convertPoint(e.getComponent(), e.getPoint(), root);
                    drag.setLocation(sp);
                }
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e)) {
                    Point scr = e.getLocationOnScreen();
                    setLocation(scr.x - drag.x, scr.y - drag.y);
                }
            }
        };
        head.addMouseListener(dragger);
        head.addMouseMotionListener(dragger);
        left.addMouseListener(dragger);
        left.addMouseMotionListener(dragger);
        fileTab.addMouseListener(dragger);
        fileTab.addMouseMotionListener(dragger);
        logoIcon.addMouseListener(dragger);
        logoIcon.addMouseMotionListener(dragger);

        // ---- Code Editor Area + Syntax Highlighting + Dark Scrollbars ----
        code.setEditable(true);
        code.setOpaque(false);
        code.setBackground(ED_BG);
        code.setForeground(TEXT);
        code.setFont(new Font(MONO, Font.PLAIN, 13));
        code.setBorder(new EmptyBorder(12, 12, 12, 12));
        code.setCaretColor(ACCENT);
        code.setSelectionColor(new Color(0x283A63));
        code.setSelectedTextColor(TEXT);
        applyLineSpacing();

        code.addCaretListener(e -> code.repaint());
        code.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { onDocChange(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { onDocChange(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { }
        });
        code.addKeyListener(new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e) {
                if (diffMode && e.getKeyChar() != KeyEvent.CHAR_UNDEFINED
                        && !e.isControlDown() && !e.isAltDown()) {
                    writeCode(fullCode, false);
                }
            }
        });

        highlightTimer = new javax.swing.Timer(90, e -> rehighlightAsync());
        highlightTimer.setRepeats(false);

        scroll = new JScrollPane(code);
        styleDarkScrollPane(scroll, ED_BG, GUT_BG);
        scroll.setRowHeaderView(gutter);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        scroll.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED);

        // ---- Output Console Panel (~156px) ----
        JPanel consolePanel = new JPanel(new BorderLayout());
        consolePanel.setBackground(CON_BG);
        consolePanel.setPreferredSize(new Dimension(100, 156));
        consolePanel.setMinimumSize(new Dimension(100, 96));

        JPanel consoleHead = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(CON_HDR);
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(LINE);
                g2.drawLine(0, getHeight() - 1, getWidth(), getHeight() - 1);
                g2.dispose();
            }
        };
        consoleHead.setOpaque(false);
        consoleHead.setPreferredSize(new Dimension(100, 32));
        consoleHead.setBorder(new EmptyBorder(4, 12, 4, 10));

        JPanel conLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        conLeft.setOpaque(false);
        JLabel outTitle = new JLabel("O U T P U T");
        outTitle.setForeground(new Color(0x94A3B8));
        outTitle.setFont(Fnt.get(Font.BOLD, 10f));
        conLeft.add(outTitle);
        conLeft.add(statusPill);

        clearOutBtn = new IdePill("Clear", IdePill.SUBTLE);
        clearOutBtn.addActionListener(e -> clearConsole());
        JPanel conRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 2));
        conRight.setOpaque(false);
        conRight.add(clearOutBtn);

        consoleHead.add(conLeft, BorderLayout.WEST);
        consoleHead.add(conRight, BorderLayout.EAST);

        consolePane.setEditable(false);
        consolePane.setBackground(CON_BG);
        consolePane.setForeground(new Color(0xCBD5E1));
        consolePane.setFont(new Font(MONO, Font.PLAIN, 12));
        consolePane.setBorder(new EmptyBorder(8, 10, 8, 10));
        consolePane.setCaretColor(CON_BG);

        consoleScroll = new JScrollPane(consolePane);
        styleDarkScrollPane(consoleScroll, CON_BG, CON_BG);

        // Sleek rounded stdin input pill
        JPanel stdinWrap = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                g.setColor(CON_BG);
                g.fillRect(0, 0, getWidth(), getHeight());
            }
        };
        stdinWrap.setOpaque(true);
        stdinWrap.setBackground(CON_BG);
        stdinWrap.setBorder(new EmptyBorder(4, 10, 8, 10));

        stdinField.setPreferredSize(new Dimension(100, 30));
        stdinField.setEnabled(false);
        stdinField.addActionListener(e -> sendStdin());

        stdinWrap.add(stdinField, BorderLayout.CENTER);

        consolePanel.add(consoleHead, BorderLayout.NORTH);
        consolePanel.add(consoleScroll, BorderLayout.CENTER);
        consolePanel.add(stdinWrap, BorderLayout.SOUTH);

        // ---- Resizable Split Between Editor and Output Console ----
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, scroll, consolePanel);
        split.setBorder(BorderFactory.createEmptyBorder());
        split.setOpaque(false);
        split.setResizeWeight(0.74);
        split.setDividerSize(4);
        split.setContinuousLayout(true);
        split.setUI(new javax.swing.plaf.basic.BasicSplitPaneUI() {
            @Override public javax.swing.plaf.basic.BasicSplitPaneDivider createDefaultDivider() {
                return new javax.swing.plaf.basic.BasicSplitPaneDivider(this) {
                    private boolean hover = false;
                    {
                        setBorder(BorderFactory.createEmptyBorder());
                        addMouseListener(new MouseAdapter() {
                            @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                            @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
                        });
                    }
                    @Override public void paint(Graphics g) {
                        Graphics2D g2 = (Graphics2D) g.create();
                        int w = getWidth(), h = getHeight();
                        if (hover) {
                            g2.setPaint(new GradientPaint(0, 0, ACCENT, w, 0, VIOLET));
                        } else {
                            g2.setColor(DIV_BG);
                        }
                        g2.fillRect(0, 0, w, h);
                        g2.setColor(new Color(255, 255, 255, hover ? 90 : 28));
                        int cx = w / 2, cy = h / 2;
                        g2.fillRect(cx - 16, cy, 32, 1);
                        g2.dispose();
                    }
                };
            }
        });

        // ---- Compact 24px Bottom Status Footer ----
        JPanel statusFooter = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(STAT_BG);
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(LINE);
                g2.drawLine(0, 0, getWidth(), 0);
                g2.dispose();
            }
        };
        statusFooter.setOpaque(false);
        statusFooter.setPreferredSize(new Dimension(100, 24));
        statusFooter.setBorder(new EmptyBorder(0, 12, 0, 6));

        footerMetaLbl.setForeground(MUTED);
        footerMetaLbl.setFont(Fnt.get(Font.PLAIN, 10.5f));

        JPanel footerRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 2));
        footerRight.setOpaque(false);
        JLabel brandVerLbl = new JLabel("PROTON IDE \u00B7 " + main.APP_VERSION);
        brandVerLbl.setForeground(new Color(0x475569));
        brandVerLbl.setFont(Fnt.get(Font.PLAIN, 10.5f));

        JComponent resizeGrip = new JComponent() {
            {
                setPreferredSize(new Dimension(16, 16));
                setCursor(Cursor.getPredefinedCursor(Cursor.SE_RESIZE_CURSOR));
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(new Color(148, 163, 184, 85));
                int w = getWidth(), h = getHeight();
                g2.drawLine(w - 4, h - 10, w - 10, h - 4);
                g2.drawLine(w - 4, h - 6, w - 6, h - 4);
                g2.dispose();
            }
        };
        MouseAdapter resizer = new MouseAdapter() {
            private Point startScr;
            private Dimension startSz;
            @Override public void mousePressed(MouseEvent e) {
                startScr = e.getLocationOnScreen();
                startSz = ProtonIDE.this.getSize();
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (startScr == null || startSz == null) return;
                Point cur = e.getLocationOnScreen();
                Dimension min = getMinimumSize();
                int nw = Math.max(min.width, startSz.width + (cur.x - startScr.x));
                int nh = Math.max(min.height, startSz.height + (cur.y - startScr.y));
                setSize(nw, nh);
                revalidate();
            }
        };
        resizeGrip.addMouseListener(resizer);
        resizeGrip.addMouseMotionListener(resizer);

        footerRight.add(brandVerLbl);
        footerRight.add(resizeGrip);

        statusFooter.add(footerMetaLbl, BorderLayout.WEST);
        statusFooter.add(footerRight, BorderLayout.EAST);

        root.add(head, BorderLayout.NORTH);
        root.add(split, BorderLayout.CENTER);
        root.add(statusFooter, BorderLayout.SOUTH);
        setContentPane(root);

        updateHeaderState();
    }

    private static void styleDarkScrollPane(JScrollPane sp, Color viewBg, Color cornerBg) {
        sp.setBorder(BorderFactory.createEmptyBorder());
        sp.setViewportBorder(BorderFactory.createEmptyBorder());
        sp.setOpaque(true);
        sp.setBackground(viewBg);
        sp.getViewport().setOpaque(true);
        sp.getViewport().setBackground(viewBg);

        JScrollBar vsb = sp.getVerticalScrollBar();
        JScrollBar hsb = sp.getHorizontalScrollBar();
        if (vsb != null) {
            vsb.setOpaque(false);
            vsb.setBorder(BorderFactory.createEmptyBorder());
            vsb.setUnitIncrement(18);
            vsb.setUI(new DarkScrollBarUI(viewBg));
        }
        if (hsb != null) {
            hsb.setOpaque(false);
            hsb.setBorder(BorderFactory.createEmptyBorder());
            hsb.setUnitIncrement(18);
            hsb.setUI(new DarkScrollBarUI(viewBg));
        }
        sp.setCorner(ScrollPaneConstants.LOWER_RIGHT_CORNER, solidCorner(viewBg));
        sp.setCorner(ScrollPaneConstants.UPPER_RIGHT_CORNER, solidCorner(viewBg));
        sp.setCorner(ScrollPaneConstants.LOWER_LEFT_CORNER, solidCorner(cornerBg));
    }

    private static JPanel solidCorner(Color bg) {
        JPanel p = new JPanel();
        p.setOpaque(true);
        p.setBackground(bg);
        return p;
    }

    private void applyLineSpacing() {
        SimpleAttributeSet pa = new SimpleAttributeSet();
        StyleConstants.setLineSpacing(pa, 0.36f);
        updatingDoc = true;
        try {
            code.getStyledDocument().setParagraphAttributes(0, code.getDocument().getLength(), pa, false);
        } catch (Throwable ignored) {
        } finally {
            updatingDoc = false;
        }
    }

    /* ---------------- public API used by Brain / ProtonFrame ---------------- */

    void setDebugContext(Brain b, java.util.function.Consumer<Boolean> thinkingHook) {
        this.debugBrain = b;
        this.thinkingHook = thinkingHook;
    }

    void acceptDiffAction() {
        if (diffMode) writeCode(fullCode, false);
    }

    void setWorkspaceFile(File f) {
        this.activeFile = f;
        if (f != null) {
            this.activeFileName = f.getName();
            String l = Brain.langForName(f.getName());
            if (!l.isEmpty()) this.activeLang = l;
            edt(() -> updateHeaderState());
        }
    }

    File getWorkspaceFile() { return activeFile; }
    String getFileName() { return activeFileName; }
    String getLang() { return activeLang; }
    String getLastErrorOutput() { return lastErrorOutput; }
    void clearErrorOutput() { lastErrorOutput = ""; }
    boolean isCompileVisibleForTest() { return compileBtn.isVisible(); }

    void begin(String file, String lang, boolean keepCode) {
        edt(() -> {
            if (file != null && !file.isEmpty()) {
                activeFileName = file;
                activeFile = new File(Brain.workspaceDir(), file);
            }
            if (lang != null && !lang.isEmpty()) activeLang = lang;
            if (!keepCode) {
                stopReveal();
                diffMode = false;
                acceptDiffBtn.setVisible(false);
                toolsRight.revalidate();
                toolsRight.repaint();
                code.rowKinds.clear();
                clearDoc();
                fullCode = "";
                compiledOk = false;
                lastErrorOutput = "";
            }
            updateHeaderState();
            status("THINKING", ACCENT);
            showWindow();
        });
    }

    void writeCode(String text, boolean animate) {
        final String t = norm(text);
        edt(() -> {
            stopReveal();
            diffMode = false;
            acceptDiffBtn.setVisible(false);
            toolsRight.revalidate();
            toolsRight.repaint();
            fullCode = t;
            compiledOk = false;
            code.rowKinds.clear();
            clearDoc();
            String[] lines = splitLines(t);
            if (animate && lines.length > 0) {
                revealLines = lines;
                revealAt = 0;
                status("WRITING", ACCENT);
                reveal = new javax.swing.Timer(16, e -> {
                    updatingDoc = true;
                    try {
                        int step = Math.max(1, revealLines.length / 120);
                        for (int i = 0; i < step && revealAt < revealLines.length; i++) {
                            appendEditorLine(revealLines[revealAt], TEXT, revealAt < revealLines.length - 1);
                            revealAt++;
                        }
                    } finally {
                        updatingDoc = false;
                    }
                    applyLineSpacing();
                    gutter.revalidate();
                    gutter.repaint();
                    updateFooterMeta();
                    if (revealAt >= revealLines.length) {
                        stopReveal();
                        applySyntaxHighlighting(t, activeLang);
                        status("READY", new Color(0x94A3B8));
                        code.setCaretPosition(0);
                    } else {
                        code.setCaretPosition(code.getDocument().getLength());
                    }
                });
                reveal.start();
            } else {
                updatingDoc = true;
                try {
                    code.getStyledDocument().insertString(0, t, defaultEditorAttrs());
                } catch (Throwable ignored) {
                } finally {
                    updatingDoc = false;
                }
                applyLineSpacing();
                applySyntaxHighlighting(t, activeLang);
                gutter.revalidate();
                gutter.repaint();
                updateFooterMeta();
                status("READY", new Color(0x94A3B8));
                code.setCaretPosition(0);
            }
            showWindow();
        });
    }

    /** Renders the change from oldCode to newCode with red/green highlights and gutter markers. */
    void applyDiff(String oldCode, String newCode) {
        final String nu = norm(newCode);
        final String old = norm(oldCode);
        Thread th = new Thread(() -> {
            List<DiffOp> ops = diffLines(splitLines(old), splitLines(nu));
            SwingUtilities.invokeLater(() -> applyPrecomputedDiff(nu, ops, null));
        }, "proton-ide-diff");
        th.setDaemon(true);
        th.start();
    }

    /** Applies precomputed diff ops on EDT with syntax coloring + translucent +/- row shading. */
    void applyPrecomputedDiff(String newCode, List<DiffOp> ops, String summary) {
        final String nu = norm(newCode);
        edt(() -> {
            stopReveal();
            diffMode = true;
            fullCode = nu;
            compiledOk = false;
            code.addRows.clear();
            code.delRows.clear();
            code.rowKinds.clear();
            clearDoc();
            StringBuilder joined = new StringBuilder();
            int adds = 0, dels = 0;
            for (int i = 0; i < ops.size(); i++) {
                DiffOp op = ops.get(i);
                joined.append(op.text);
                if (i < ops.size() - 1) joined.append('\n');
                code.rowKinds.add(op.kind);
                if (op.kind == '+') { code.addRows.add(i); adds++; }
                else if (op.kind == '-') { code.delRows.add(i); dels++; }
            }
            updatingDoc = true;
            try {
                code.getStyledDocument().insertString(0, joined.toString(), defaultEditorAttrs());
            } catch (Throwable ignored) {
            } finally {
                updatingDoc = false;
            }
            applyLineSpacing();
            applySyntaxHighlighting(joined.toString(), activeLang);
            acceptDiffBtn.setVisible(true);
            toolsRight.revalidate();
            toolsRight.repaint();
            gutter.revalidate();
            gutter.repaint();
            updateFooterMeta();
            status("DIFF +" + adds + " -" + dels, ACCENT);
            code.setCaretPosition(0);
            code.repaint();
            if (summary != null && !summary.isEmpty()) {
                appendConsole("[debug] Applied +" + adds + " / -" + dels + " lines \u2014 " + summary + "\n", OK);
            }
            showWindow();
        });
    }

    void status(String text, Color c) {
        edt(() -> statusPill.setState(text, c));
    }

    String getCode() {
        if (!diffMode && reveal == null) {
            fullCode = getEditorText();
        }
        return fullCode;
    }

    void stopProcess() {
        Process p = activeProc;
        if (p != null && p.isAlive()) {
            try { p.descendants().forEach(ProcessHandle::destroyForcibly); } catch (Throwable ignored) {}
            try { p.destroyForcibly(); } catch (Throwable ignored) {}
        }
        activeProc = null;
        edt(() -> {
            stdinField.setEnabled(false);
            stdinField.setText("");
            runBtn.setText("Run");
            runBtn.setVariant(IdePill.PRIMARY);
        });
    }

    void closeIde() {
        stopProcess();
        stopReveal();
        setVisible(false);
    }

    void disposeWindow() {
        stopProcess();
        edt(() -> {
            stopReveal();
            setVisible(false);
            dispose();
        });
    }

    /* ---------------- toolbar actions ---------------- */

    private void copyAction() {
        String txt = getCode();
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(txt), null);
        } catch (Throwable ignored) {}
        if (copyTimer != null) copyTimer.stop();
        copyBtn.setText("\u2713 Copied");
        copyBtn.setVariant(IdePill.SUCCESS);
        copyTimer = new javax.swing.Timer(1500, e -> {
            copyBtn.setText("Copy");
            copyBtn.setVariant(IdePill.GLASS);
        });
        copyTimer.setRepeats(false);
        copyTimer.start();
    }

    private void saveAsAction() {
        final String codeTxt = getCode();
        final File curDir = activeFile != null && activeFile.getParentFile() != null
                ? activeFile.getParentFile()
                : Brain.workspaceDir();
        final String fname = activeFileName;
        saveAsBtn.setEnabled(false);

        Thread th = new Thread(() -> {
            try {
                String chosenPath = openNativeSaveDialog(curDir, fname);
                if (chosenPath == null || chosenPath.trim().isEmpty()) return;
                final File dest = new File(chosenPath.trim());
                if (dest.getParentFile() != null && !dest.getParentFile().isDirectory()) {
                    dest.getParentFile().mkdirs();
                }
                Files.writeString(dest.toPath(), codeTxt, StandardCharsets.UTF_8);
                SwingUtilities.invokeLater(() -> {
                    activeFile = dest;
                    activeFileName = dest.getName();
                    String lang = Brain.langForName(activeFileName);
                    if (!lang.isEmpty()) activeLang = lang;
                    compiledOk = false;
                    updateHeaderState();
                    if (saveTimer != null) saveTimer.stop();
                    saveAsBtn.setText("\u2713 Saved");
                    saveAsBtn.setVariant(IdePill.SUCCESS);
                    saveTimer = new javax.swing.Timer(1500, e -> {
                        saveAsBtn.setText("Save As");
                        saveAsBtn.setVariant(IdePill.GLASS);
                    });
                    saveTimer.setRepeats(false);
                    saveTimer.start();
                    appendConsole("[saved: " + dest.getAbsolutePath() + "]\n", MUTED);
                });
            } catch (Throwable ex) {
                final String err = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                SwingUtilities.invokeLater(() -> {
                    appendConsole("Save failed: " + err + "\n", ERR);
                    status("SAVE FAILED", ERR);
                });
            } finally {
                SwingUtilities.invokeLater(() -> saveAsBtn.setEnabled(true));
            }
        }, "proton-ide-saveas");
        th.setDaemon(true);
        th.start();
    }

    private String openNativeSaveDialog(File initDir, String fileName) throws Exception {
        if (!isWindows()) {
            final String[] chosen = {null};
            SwingUtilities.invokeAndWait(() -> {
                FileDialog dlg = new FileDialog(this, "Save Code As", FileDialog.SAVE);
                if (initDir != null && initDir.isDirectory()) dlg.setDirectory(initDir.getAbsolutePath());
                dlg.setFile(fileName);
                dlg.setVisible(true);
                if (dlg.getFile() != null) chosen[0] = new File(dlg.getDirectory(), dlg.getFile()).getAbsolutePath();
            });
            return chosen[0];
        }
        String ps = "Add-Type -AssemblyName System.Windows.Forms\r\n"
                + "[System.Windows.Forms.Application]::EnableVisualStyles()\r\n"
                + "$owner = New-Object System.Windows.Forms.Form\r\n"
                + "$owner.TopMost = $true\r\n"
                + "$dlg = New-Object System.Windows.Forms.SaveFileDialog\r\n"
                + "$dlg.AutoUpgradeEnabled = $true\r\n"
                + "$dlg.Title = \"Save Code As\"\r\n"
                + "$dlg.InitialDirectory = $env:PROTON_SAVE_DIR\r\n"
                + "$dlg.FileName = $env:PROTON_SAVE_NAME\r\n"
                + "$dlg.Filter = $env:PROTON_SAVE_FILTER\r\n"
                + "$dlg.OverwritePrompt = $true\r\n"
                + "if ($dlg.ShowDialog($owner) -eq [System.Windows.Forms.DialogResult]::OK) {\r\n"
                + "    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8\r\n"
                + "    [Console]::WriteLine($dlg.FileName)\r\n"
                + "}\r\n"
                + "$owner.Dispose()\r\n";
        String enc = Base64.getEncoder().encodeToString(ps.getBytes(StandardCharsets.UTF_16LE));
        ProcessBuilder pb = new ProcessBuilder(
                "powershell.exe", "-NoProfile", "-STA", "-WindowStyle", "Hidden", "-EncodedCommand", enc);
        Map<String, String> env = pb.environment();
        if (initDir != null) {
            if (!initDir.isDirectory()) initDir.mkdirs();
            env.put("PROTON_SAVE_DIR", initDir.getAbsolutePath());
        } else {
            env.put("PROTON_SAVE_DIR", Brain.workspaceDir().getAbsolutePath());
        }
        env.put("PROTON_SAVE_NAME", fileName == null ? "code.txt" : fileName);
        env.put("PROTON_SAVE_FILTER", buildWindowsSaveFilter(fileName));
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor(120, TimeUnit.SECONDS);
        return out.isEmpty() ? null : out;
    }

    private static String buildWindowsSaveFilter(String fileName) {
        String ext = extOf(fileName);
        if (ext.isEmpty()) return "All Files (*.*)|*.*";
        String label = ext.toUpperCase(Locale.ROOT) + " Files (*." + ext + ")|*." + ext + "|All Files (*.*)|*.*";
        return label;
    }

    void compileAction() {
        if (diffMode) writeCode(fullCode, false);
        Thread th = new Thread(() -> {
            File target = ensureSavedWorkspaceFile();
            if (target == null) return;
            runCompileStep(target);
        }, "proton-ide-compile");
        th.setDaemon(true);
        th.start();
    }

    void runOrStopAction() {
        if (activeProc != null && activeProc.isAlive()) {
            stopProcess();
            appendConsole("\n[process stopped by user]\n", MUTED);
            status("STOPPED", MUTED);
            return;
        }
        if (diffMode) writeCode(fullCode, false);
        Thread th = new Thread(() -> {
            File target = ensureSavedWorkspaceFile();
            if (target == null) return;
            runTargetFile(target);
        }, "proton-ide-run");
        th.setDaemon(true);
        th.start();
    }

    void debugAction() {
        final String oldCode = getCode();
        final String fname = activeFileName;
        final String errOut = lastErrorOutput == null ? "" : lastErrorOutput.trim();
        final File targetFile = activeFile != null ? activeFile : new File(Brain.workspaceDir(), fname);
        final Brain b = debugBrain;
        final java.util.function.Consumer<Boolean> thHook = thinkingHook;

        debugBtn.setEnabled(false);
        debugBtn.setText("Debugging\u2026");
        status("DEBUGGING\u2026", VIOLET);
        appendConsole("[debug] Sending " + fname + " to PROTON...\n", ACCENT);
        if (thHook != null) thHook.accept(true);

        Thread th = new Thread(() -> {
            try {
                if (b == null) {
                    SwingUtilities.invokeLater(() -> {
                        appendConsole("[debug] PROTON Brain is not attached.\n", ERR);
                        status("DEBUG FAILED", ERR);
                    });
                    return;
                }
                Brain.DebugResult res = b.debugCode(fname, oldCode, errOut);
                if (res.truncated) {
                    SwingUtilities.invokeLater(() -> logWarn("[warn] Output was truncated by model token limit"));
                }
                if (res.error != null || res.fixedCode == null || res.fixedCode.trim().isEmpty()) {
                    final String msg = res.error != null ? res.error : "No usable fixed code returned.";
                    SwingUtilities.invokeLater(() -> {
                        appendConsole("[debug] Failed: " + msg + "\n", ERR);
                        status("DEBUG FAILED", ERR);
                    });
                    return;
                }

                String fixed = norm(res.fixedCode);
                List<DiffOp> ops = diffLines(splitLines(oldCode), splitLines(fixed));

                try {
                    if (targetFile.getParentFile() != null && !targetFile.getParentFile().isDirectory()) {
                        targetFile.getParentFile().mkdirs();
                    }
                    Files.writeString(targetFile.toPath(), fixed, StandardCharsets.UTF_8);
                } catch (Throwable ignored) {}

                b.ideCode = fixed;
                b.ideFile = fname;
                b.ideActive = true;
                lastErrorOutput = "";

                final String summary = (res.summary == null || res.summary.trim().isEmpty())
                        ? ("Fixed issues in " + fname)
                        : res.summary.trim();

                SwingUtilities.invokeLater(() -> applyPrecomputedDiff(fixed, ops, summary));

                new Thread(() -> {
                    try { b.speak(summary); } catch (Throwable ignored) {}
                }, "proton-debug-tts").start();
            } catch (Exception ex) {
                final String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                SwingUtilities.invokeLater(() -> {
                    appendConsole("[debug] Error: " + msg + "\n", ERR);
                    status("DEBUG FAILED", ERR);
                });
            } finally {
                SwingUtilities.invokeLater(() -> {
                    debugBtn.setText("Debug");
                    debugBtn.setEnabled(true);
                    if (thHook != null) thHook.accept(false);
                });
            }
        }, "proton-ide-debug");
        th.setDaemon(true);
        th.start();
    }

    /* ---------------- compile / run internals ---------------- */

    private File ensureSavedWorkspaceFile() {
        try {
            String content = getCode();
            File dir = Brain.workspaceDir();
            if (!dir.isDirectory()) dir.mkdirs();
            String ext = extOf(activeFileName);
            if ("java".equals(ext) || "java".equals(activeLang)) {
                String resolved = Brain.resolveJavaFileName(content, activeFileName);
                if (!resolved.equals(activeFileName)) {
                    activeFileName = resolved;
                    activeFile = new File(dir, activeFileName);
                    edt(this::updateHeaderState);
                }
            }
            if (activeFile == null) activeFile = new File(dir, activeFileName);
            if (activeFile.getParentFile() != null && !activeFile.getParentFile().isDirectory()) {
                activeFile.getParentFile().mkdirs();
            }
            Files.writeString(activeFile.toPath(), content, StandardCharsets.UTF_8);
            return activeFile;
        } catch (Throwable ex) {
            lastErrorOutput = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            status("SAVE FAILED", ERR);
            appendConsole("Failed to write workspace file: " + lastErrorOutput + "\n", ERR);
            return null;
        }
    }

    private boolean runCompileStep(File target) {
        String ext = extOf(target.getName());
        List<String> cmd = buildCompileCmd(target, ext);
        if (cmd == null) return true;

        clearConsolePreserveErrors(false);
        status("COMPILING\u2026", ACCENT);
        appendConsole("$ " + String.join(" ", cmd) + "\n", MUTED);

        StringBuilder errBuf = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (target.getParentFile() != null) pb.directory(target.getParentFile());
            Process proc = pb.start();
            int rc = streamProcessOutput(proc, errBuf, false);
            if (rc == 0) {
                compiledOk = true;
                lastCompiledStamp = System.currentTimeMillis();
                lastErrorOutput = "";
                status("\u2713 Compiled", OK);
                appendConsole("\u2713 Compiled successfully (exit 0)\n", OK);
                return true;
            } else {
                compiledOk = false;
                String msg = errBuf.toString().trim();
                lastErrorOutput = msg.isEmpty() ? ("Compiler exited with code " + rc) : msg;
                status("\u2717 Compile failed", ERR);
                appendConsole("\u2717 Compile failed (exit " + rc + ")\n", ERR);
                return false;
            }
        } catch (Throwable ex) {
            compiledOk = false;
            lastErrorOutput = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            status("\u2717 Compile failed", ERR);
            appendConsole("Compiler launch failed: " + lastErrorOutput + "\n", ERR);
            return false;
        }
    }

    private void runTargetFile(File target) {
        String ext = extOf(target.getName());
        if ("html".equals(ext) || "htm".equals(ext)) {
            clearConsolePreserveErrors(false);
            try {
                if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(target.toURI());
                status("OPENED IN BROWSER", OK);
                appendConsole("[opened in default browser: " + target.getAbsolutePath() + "]\n", OK);
                lastErrorOutput = "";
            } catch (Throwable ex) {
                lastErrorOutput = String.valueOf(ex.getMessage());
                status("OPEN FAILED", ERR);
                appendConsole("Failed to open HTML: " + lastErrorOutput + "\n", ERR);
            }
            return;
        }

        if (isCompiledExt(ext)) {
            boolean needsCompile = !compiledOk;
            if ("java".equals(ext)) {
                String clsName = baseName(target.getName());
                File clsFile = new File(target.getParentFile(), clsName + ".class");
                if (!clsFile.isFile() || clsFile.lastModified() < target.lastModified()) needsCompile = true;
            } else if ("c".equals(ext) || "cpp".equals(ext) || "cc".equals(ext) || "rs".equals(ext) || "go".equals(ext)) {
                File exe = new File(target.getParentFile(), baseName(target.getName()) + (isWindows() ? ".exe" : ""));
                if (!exe.isFile() || exe.lastModified() < target.lastModified()) needsCompile = true;
            }
            if (needsCompile && !runCompileStep(target)) return;
        } else {
            clearConsolePreserveErrors(false);
        }

        List<String> cmd = buildRunCmd(target, ext);
        if (cmd == null) {
            appendConsole("No runtime configured for ." + ext + " files.\n", ERR);
            status("UNSUPPORTED", ERR);
            return;
        }

        status("RUNNING", ACCENT);
        appendConsole("$ " + String.join(" ", cmd) + "\n", MUTED);

        StringBuilder errBuf = new StringBuilder();
        try {
            Process proc = startWithFallback(cmd, target, ext);
            activeProc = proc;
            edt(() -> {
                runBtn.setText("Stop");
                runBtn.setVariant(IdePill.DANGER);
                stdinField.setEnabled(true);
            });
            int rc = streamProcessOutput(proc, errBuf, true);
            activeProc = null;
            edt(() -> {
                stdinField.setEnabled(false);
                stdinField.setText("");
                runBtn.setText("Run");
                runBtn.setVariant(IdePill.PRIMARY);
            });
            if (rc == 0) {
                lastErrorOutput = "";
                status("READY", OK);
                appendConsole("\nProcess exited with code 0\n", OK);
            } else {
                String msg = errBuf.toString().trim();
                lastErrorOutput = msg.isEmpty() ? ("Process exited with code " + rc) : msg;
                status("EXIT " + rc, ERR);
                appendConsole("\nProcess exited with code " + rc + "\n", ERR);
            }
        } catch (Throwable ex) {
            activeProc = null;
            edt(() -> {
                stdinField.setEnabled(false);
                runBtn.setText("Run");
                runBtn.setVariant(IdePill.PRIMARY);
            });
            lastErrorOutput = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            status("RUN FAILED", ERR);
            appendConsole("Execution failed: " + lastErrorOutput + "\n", ERR);
        }
    }

    private Process startWithFallback(List<String> cmd, File target, String ext) throws IOException {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (target.getParentFile() != null) pb.directory(target.getParentFile());
            return pb.start();
        } catch (IOException ex) {
            if ("py".equals(ext) && "python".equals(cmd.get(0))) {
                List<String> alt = new ArrayList<>(cmd);
                alt.set(0, "py");
                ProcessBuilder pb = new ProcessBuilder(alt);
                if (target.getParentFile() != null) pb.directory(target.getParentFile());
                return pb.start();
            }
            throw ex;
        }
    }

    private int streamProcessOutput(Process proc, StringBuilder errBuf, boolean collectOutOnError) throws InterruptedException {
        final StringBuilder outBuf = new StringBuilder();
        Thread tOut = new Thread(() -> pipeStream(proc.getInputStream(), new Color(0xE2E8F0), outBuf), "proton-ide-out");
        Thread tErr = new Thread(() -> pipeStream(proc.getErrorStream(), ERR, errBuf), "proton-ide-err");
        tOut.setDaemon(true);
        tErr.setDaemon(true);
        tOut.start();
        tErr.start();
        int rc = proc.waitFor();
        tOut.join(1500);
        tErr.join(1500);
        if (rc != 0 && errBuf.length() == 0 && collectOutOnError && outBuf.length() > 0) {
            errBuf.append(outBuf);
        }
        return rc;
    }

    private void pipeStream(InputStream in, Color fg, StringBuilder capture) {
        try (BufferedInputStream bis = new BufferedInputStream(in)) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = bis.read(buf)) != -1) {
                String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                if (capture != null && capture.length() < 16000) capture.append(chunk);
                appendConsole(chunk, fg);
            }
        } catch (Throwable ignored) {}
    }

    private void sendStdin() {
        Process p = activeProc;
        String line = stdinField.getText();
        stdinField.setText("");
        if (p == null || !p.isAlive()) return;
        try {
            OutputStream os = p.getOutputStream();
            os.write((line + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
            os.flush();
            appendConsole("> " + line + "\n", ACCENT);
        } catch (Throwable ex) {
            appendConsole("stdin error: " + ex.getMessage() + "\n", ERR);
        }
    }

    private static List<String> buildCompileCmd(File target, String ext) {
        String p = target.getAbsolutePath();
        File parent = target.getParentFile();
        String base = baseName(target.getName());
        String exeOut = (parent != null ? new File(parent, base + (isWindows() ? ".exe" : "")) : new File(base + ".exe")).getAbsolutePath();
        switch (ext) {
            case "java":
                return Arrays.asList(findJdkTool("javac"), "-encoding", "UTF-8", p);
            case "c":
                return Arrays.asList("gcc", p, "-o", exeOut);
            case "cpp": case "cc":
                return Arrays.asList("g++", p, "-o", exeOut);
            case "rs":
                return Arrays.asList("rustc", p, "-o", exeOut);
            case "go":
                return Arrays.asList("go", "build", "-o", exeOut, p);
            case "cs":
                return Arrays.asList("csc", "/nologo", p);
            case "kt":
                return Arrays.asList("kotlinc", p, "-include-runtime", "-d",
                        (parent != null ? new File(parent, base + ".jar") : new File(base + ".jar")).getAbsolutePath());
            case "ts":
                return Arrays.asList("tsc", p);
            default:
                return null;
        }
    }

    private static List<String> buildRunCmd(File target, String ext) {
        String p = target.getAbsolutePath();
        File parent = target.getParentFile();
        String base = baseName(target.getName());
        switch (ext) {
            case "java":
                return Arrays.asList(findJdkTool("java"), "-cp",
                        parent != null ? parent.getAbsolutePath() : ".", base);
            case "py":
                return Arrays.asList("python", "-u", p);
            case "js": case "mjs": case "cjs":
                return Arrays.asList("node", p);
            case "c": case "cpp": case "cc": case "rs": case "go":
                return Collections.singletonList((parent != null
                        ? new File(parent, base + (isWindows() ? ".exe" : ""))
                        : new File(base + (isWindows() ? ".exe" : ""))).getAbsolutePath());
            case "cs":
                return Collections.singletonList((parent != null
                        ? new File(parent, base + ".exe")
                        : new File(base + ".exe")).getAbsolutePath());
            case "kt":
                return Arrays.asList(findJdkTool("java"), "-jar",
                        (parent != null ? new File(parent, base + ".jar") : new File(base + ".jar")).getAbsolutePath());
            case "ts":
                return Arrays.asList("node",
                        (parent != null ? new File(parent, base + ".js") : new File(base + ".js")).getAbsolutePath());
            case "ps1":
                return Arrays.asList("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", p);
            case "bat": case "cmd":
                return Arrays.asList("cmd", "/c", p);
            case "sh":
                return Arrays.asList("bash", p);
            default:
                return null;
        }
    }

    private static String findJdkTool(String name) {
        String exe = isWindows() ? name + ".exe" : name;
        String jh = System.getProperty("java.home", "");
        if (!jh.isEmpty()) {
            File f = new File(jh, "bin" + File.separator + exe);
            if (f.isFile()) return f.getAbsolutePath();
            File f2 = new File(jh + File.separator + "..", "bin" + File.separator + exe);
            if (f2.isFile()) return f2.getAbsolutePath();
        }
        return name;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    static boolean isCompiledExt(String ext) {
        return ext != null && COMPILED_EXTS.contains(ext.toLowerCase(Locale.ROOT));
    }

    private static String extOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static String baseName(String name) {
        if (name == null) return "Main";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /* ---------------- UI state & internals ---------------- */

    private void updateHeaderState() {
        fileTab.setFileName(activeFileName);
        String ext = extOf(activeFileName);
        String badge = shortLangBadge(activeLang, ext);
        langPill.setLabel(badge);
        boolean compiled = isCompiledExt(ext) || "java".equalsIgnoreCase(activeLang)
                || "c".equalsIgnoreCase(activeLang) || "cpp".equalsIgnoreCase(activeLang)
                || "csharp".equalsIgnoreCase(activeLang) || "go".equalsIgnoreCase(activeLang)
                || "rust".equalsIgnoreCase(activeLang) || "typescript".equalsIgnoreCase(activeLang);
        if (compileBtn.isVisible() != compiled) {
            compileBtn.setVisible(compiled);
            toolsRight.revalidate();
            toolsRight.repaint();
        }
        updateFooterMeta();
    }

    private static String shortLangBadge(String lang, String ext) {
        String l = lang == null ? "" : lang.toLowerCase(Locale.ROOT);
        if ("python".equals(l) || "py".equals(ext)) return "PY";
        if ("javascript".equals(l) || "js".equals(ext)) return "JS";
        if ("typescript".equals(l) || "ts".equals(ext)) return "TS";
        if ("powershell".equals(l) || "ps1".equals(ext)) return "PS1";
        if (!l.isEmpty()) return l.toUpperCase(Locale.ROOT);
        return ext.isEmpty() ? "TEXT" : ext.toUpperCase(Locale.ROOT);
    }

    private void updateFooterMeta() {
        int lineCount = Math.max(1, code.getDocument().getDefaultRootElement().getElementCount());
        String badge = shortLangBadge(activeLang, extOf(activeFileName));
        footerMetaLbl.setText(lineCount + (lineCount == 1 ? " line" : " lines") + " \u00B7 " + badge + " \u00B7 UTF-8");
    }

    private void onDocChange() {
        if (updatingDoc || diffMode) return;
        fullCode = getEditorText();
        compiledOk = false;
        if (highlightTimer != null) highlightTimer.restart();
        SwingUtilities.invokeLater(() -> {
            gutter.revalidate();
            gutter.repaint();
            updateFooterMeta();
        });
    }

    private void rehighlightAsync() {
        if (updatingDoc || diffMode) return;
        applySyntaxHighlighting(getEditorText(), activeLang);
    }

    private static SimpleAttributeSet defaultEditorAttrs() {
        SimpleAttributeSet at = new SimpleAttributeSet();
        StyleConstants.setFontFamily(at, MONO);
        StyleConstants.setFontSize(at, 13);
        StyleConstants.setForeground(at, TEXT);
        return at;
    }

    private void applySyntaxHighlighting(String text, String lang) {
        if (text == null || text.isEmpty()) return;
        final List<SyntaxHighlighter.Span> spans = SyntaxHighlighter.tokenize(text, lang, activeFileName);
        updatingDoc = true;
        try {
            StyledDocument doc = code.getStyledDocument();
            doc.setCharacterAttributes(0, doc.getLength(), SyntaxHighlighter.DEFAULT_ATTR, true);
            for (SyntaxHighlighter.Span sp : spans) {
                if (sp.start >= 0 && sp.end <= doc.getLength() && sp.end > sp.start) {
                    doc.setCharacterAttributes(sp.start, sp.end - sp.start, sp.attr, true);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            updatingDoc = false;
        }
    }

    private String getEditorText() {
        try {
            javax.swing.text.Document d = code.getDocument();
            return d.getText(0, d.getLength());
        } catch (Throwable ignored) {
            return fullCode;
        }
    }

    private void showWindow() {
        if (!isVisible()) position();
        setVisible(true);
        toFront();
    }

    private void position() {
        try {
            Rectangle b = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            int x = b.x + (b.width - getWidth()) / 2;
            int y = b.y + (b.height - getHeight()) / 2 - 12;
            setLocation(Math.max(b.x + 12, x), Math.max(b.y + 12, y));
        } catch (Throwable ignored) {}
    }

    private void clearDoc() {
        updatingDoc = true;
        try {
            code.getStyledDocument().remove(0, code.getStyledDocument().getLength());
        } catch (Throwable ignored) {
        } finally {
            updatingDoc = false;
        }
        code.addRows.clear();
        code.delRows.clear();
        code.repaint();
        gutter.repaint();
    }

    private void appendEditorLine(String line, Color fg, boolean withNewline) {
        SimpleAttributeSet at = defaultEditorAttrs();
        StyleConstants.setForeground(at, fg);
        try {
            code.getStyledDocument().insertString(
                    code.getStyledDocument().getLength(),
                    line + (withNewline ? "\n" : ""), at);
        } catch (Throwable ignored) {}
    }

    private void clearConsole() {
        clearConsolePreserveErrors(true);
        status("READY", new Color(0x94A3B8));
    }

    private void clearConsolePreserveErrors(boolean resetLastErr) {
        if (resetLastErr) lastErrorOutput = "";
        edt(() -> {
            try { consolePane.getStyledDocument().remove(0, consolePane.getStyledDocument().getLength()); }
            catch (Throwable ignored) {}
        });
    }

    void logWarn(String msg) {
        if (msg == null || msg.isEmpty()) return;
        appendConsole(msg.endsWith("\n") ? msg : (msg + "\n"), new Color(0xFBBF24));
    }

    private void appendConsole(String text, Color fg) {
        if (text == null || text.isEmpty()) return;
        edt(() -> {
            SimpleAttributeSet at = new SimpleAttributeSet();
            StyleConstants.setFontFamily(at, MONO);
            StyleConstants.setFontSize(at, 12);
            StyleConstants.setForeground(at, fg);
            try {
                StyledDocument doc = consolePane.getStyledDocument();
                doc.insertString(doc.getLength(), text, at);
                consolePane.setCaretPosition(doc.getLength());
            } catch (Throwable ignored) {}
        });
    }

    private void stopReveal() {
        if (reveal != null) { reveal.stop(); reveal = null; }
    }

    private static void edt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    static String norm(String s) {
        if (s == null) return "";
        return s.replace("\r\n", "\n").replace('\r', '\n');
    }

    static String[] splitLines(String s) {
        String[] p = norm(s).split("\n", -1);
        if (p.length > 0 && p[p.length - 1].isEmpty()) {
            String[] q = new String[p.length - 1];
            System.arraycopy(p, 0, q, 0, q.length);
            return q;
        }
        return p;
    }

    static final class DiffOp {
        final char kind;
        final String text;
        DiffOp(char k, String t) { kind = k; text = t; }
    }

    /** Iterative DP LCS line diff; falls back to fast line-hash prefix/suffix diff for huge files. */
    static List<DiffOp> diffLines(String[] a, String[] b) {
        List<DiffOp> ops = new ArrayList<>();
        int n = a.length, m = b.length;
        if ((long) n * m > 2_000_000L) {
            int p = 0;
            while (p < n && p < m && a[p].hashCode() == b[p].hashCode() && a[p].equals(b[p])) p++;
            int s = 0;
            while (s < (n - p) && s < (m - p)
                    && a[n - 1 - s].hashCode() == b[m - 1 - s].hashCode()
                    && a[n - 1 - s].equals(b[m - 1 - s])) s++;
            for (int i = 0; i < p; i++) ops.add(new DiffOp(' ', a[i]));
            for (int i = p; i < n - s; i++) ops.add(new DiffOp('-', a[i]));
            for (int j = p; j < m - s; j++) ops.add(new DiffOp('+', b[j]));
            for (int i = n - s; i < n; i++) ops.add(new DiffOp(' ', a[i]));
            return ops;
        }
        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                dp[i][j] = a[i].equals(b[j])
                        ? dp[i + 1][j + 1] + 1
                        : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }
        int i = 0, j = 0;
        while (i < n && j < m) {
            if (a[i].equals(b[j])) { ops.add(new DiffOp(' ', a[i])); i++; j++; }
            else if (dp[i + 1][j] >= dp[i][j + 1]) { ops.add(new DiffOp('-', a[i])); i++; }
            else { ops.add(new DiffOp('+', b[j])); j++; }
        }
        while (i < n) ops.add(new DiffOp('-', a[i++]));
        while (j < m) ops.add(new DiffOp('+', b[j++]));
        return ops;
    }

    /* ---------------- custom IDE widgets ---------------- */

    private static final class DarkScrollBarUI extends javax.swing.plaf.basic.BasicScrollBarUI {
        private final Color trackBg;
        DarkScrollBarUI(Color trackBg) {
            this.trackBg = trackBg;
        }
        @Override protected void configureScrollBarColors() {
            thumbColor = new Color(148, 163, 184, 56);
            thumbHighlightColor = new Color(139, 92, 246, 140);
            trackColor = trackBg;
        }
        @Override public Dimension getPreferredSize(JComponent c) {
            return (scrollbar != null && scrollbar.getOrientation() == Adjustable.HORIZONTAL)
                    ? new Dimension(super.getPreferredSize(c).width, 8)
                    : new Dimension(8, super.getPreferredSize(c).height);
        }
        @Override protected JButton createDecreaseButton(int orientation) { return zeroBtn(); }
        @Override protected JButton createIncreaseButton(int orientation) { return zeroBtn(); }
        private static JButton zeroBtn() {
            JButton b = new JButton();
            Dimension z = new Dimension(0, 0);
            b.setPreferredSize(z);
            b.setMinimumSize(z);
            b.setMaximumSize(z);
            b.setFocusable(false);
            b.setBorderPainted(false);
            b.setContentAreaFilled(false);
            return b;
        }
        @Override protected void paintTrack(Graphics g, JComponent c, Rectangle r) {
            g.setColor(trackBg);
            g.fillRect(r.x, r.y, r.width, r.height);
        }
        @Override protected void paintThumb(Graphics g, JComponent c, Rectangle r) {
            if (r.isEmpty() || !scrollbar.isEnabled()) return;
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            boolean hot = isThumbRollover() || isDragging;
            g2.setColor(hot ? new Color(139, 92, 246, 140) : new Color(148, 163, 184, 56));
            int pad = 1;
            int w = Math.max(4, r.width - pad * 2);
            int h = Math.max(4, r.height - pad * 2);
            g2.fill(new RoundRectangle2D.Float(r.x + pad, r.y + pad, w, h, 8f, 8f));
            g2.dispose();
        }
    }

    private final class LineNumberGutter extends JComponent {
        LineNumberGutter() {
            setOpaque(true);
            setBackground(GUT_BG);
        }

        @Override public Dimension getPreferredSize() {
            int lines = Math.max(1, code.getDocument().getDefaultRootElement().getElementCount());
            int digits = Math.max(2, String.valueOf(lines).length());
            return new Dimension(digits * 8 + (diffMode ? 36 : 26), Math.max(100, code.getHeight()));
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            g2.setColor(GUT_BG);
            g2.fillRect(0, 0, w, h);
            g2.setColor(new Color(255, 255, 255, 14));
            g2.drawLine(w - 1, 0, w - 1, h);

            g2.setFont(new Font(MONO, Font.PLAIN, 12));
            FontMetrics fm = g2.getFontMetrics();
            javax.swing.text.Element root = code.getDocument().getDefaultRootElement();
            int count = root.getElementCount();
            Rectangle clip = g2.getClipBounds();
            int lineNum = 0;
            for (int i = 0; i < count; i++) {
                char kind = (diffMode && i < code.rowKinds.size()) ? code.rowKinds.get(i) : ' ';
                if (kind != '-') lineNum++;
                try {
                    Rectangle2D r = code.modelToView2D(root.getElement(i).getStartOffset());
                    if (r == null) continue;
                    int y = (int) Math.round(r.getY());
                    int lh = (int) Math.round(r.getHeight());
                    if (clip != null && (y + lh < clip.y || y > clip.y + clip.height)) continue;
                    if (kind == '+') {
                        g2.setColor(ADD_BG);
                        g2.fillRect(0, y, w - 1, Math.max(1, lh));
                        g2.setColor(new Color(0x22C55E));
                        g2.drawString("+", 7, y + fm.getAscent() + 1);
                    } else if (kind == '-') {
                        g2.setColor(DEL_BG);
                        g2.fillRect(0, y, w - 1, Math.max(1, lh));
                        g2.setColor(new Color(0xEF4444));
                        g2.drawString("-", 7, y + fm.getAscent() + 1);
                    }
                    if (kind != '-') {
                        String num = String.valueOf(lineNum);
                        g2.setColor(kind == '+' ? new Color(0x86EFAC) : new Color(0x475569));
                        g2.drawString(num, w - 14 - fm.stringWidth(num), y + fm.getAscent() + 1);
                    }
                } catch (Throwable ignored) {}
            }
            g2.dispose();
        }
    }

    private static final class FileTabPill extends JComponent {
        private String fileName;
        FileTabPill(String fileName) {
            this.fileName = fileName == null || fileName.isEmpty() ? "Main.java" : fileName;
            setOpaque(false);
        }
        void setFileName(String name) {
            this.fileName = (name == null || name.isEmpty()) ? "Main.java" : name;
            setToolTipText(this.fileName);
            revalidate();
            repaint();
        }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Fnt.get(Font.BOLD, 12f));
            return new Dimension(Math.min(260, Math.max(76, fm.stringWidth(fileName) + 24)), 28);
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 16f, 16f);
            g2.setColor(new Color(255, 255, 255, 16));
            g2.fill(rr);
            Shape oldClip = g2.getClip();
            g2.clip(rr);
            g2.setPaint(new LinearGradientPaint(0, 0, w, 0,
                    new float[]{0f, 1f}, new Color[]{ACCENT, VIOLET}));
            g2.fillRect(0, 0, w, 2);
            g2.setClip(oldClip);
            g2.setColor(new Color(255, 255, 255, 28));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);

            g2.setFont(Fnt.get(Font.BOLD, 12f));
            g2.setColor(new Color(0xF8FAFC));
            FontMetrics fm = g2.getFontMetrics();
            String draw = fileName;
            int maxW = w - 20;
            if (fm.stringWidth(draw) > maxW) {
                while (draw.length() > 3 && fm.stringWidth(draw + "\u2026") > maxW) {
                    draw = draw.substring(0, draw.length() - 1);
                }
                draw += "\u2026";
            }
            g2.drawString(draw, 12, (h + fm.getAscent() - fm.getDescent()) / 2 + 1);
            g2.dispose();
        }
    }

    private static final class LangPill extends JComponent {
        private String text;
        LangPill(String text) {
            this.text = text;
            setOpaque(false);
        }
        void setLabel(String t) {
            this.text = t == null || t.isEmpty() ? "TEXT" : t;
            revalidate();
            repaint();
        }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Fnt.get(Font.BOLD, 10f));
            return new Dimension(Math.max(42, fm.stringWidth(text) + 16), 22);
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 12f, 12f);
            g2.setColor(new Color(56, 189, 248, 30));
            g2.fill(rr);
            g2.setColor(new Color(56, 189, 248, 76));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);
            g2.setFont(Fnt.get(Font.BOLD, 10f));
            g2.setColor(ACCENT);
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(text, (w - fm.stringWidth(text)) / 2, (h + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    private static final class StatusPill extends JComponent {
        private String text;
        private Color accent;
        StatusPill(String text, Color accent) {
            this.text = cleanLabel(text);
            this.accent = accent == null ? MUTED : accent;
            setOpaque(false);
        }
        void setState(String t, Color c) {
            this.text = cleanLabel(t);
            this.accent = c == null ? MUTED : c;
            revalidate();
            repaint();
        }
        private static String cleanLabel(String s) {
            if (s == null) return "READY";
            String t = s.trim();
            if (t.startsWith("\u25CF")) t = t.substring(1).trim();
            return t.isEmpty() ? "READY" : t;
        }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Fnt.get(Font.BOLD, 10f));
            return new Dimension(Math.min(340, Math.max(66, fm.stringWidth(text) + 26)), 20);
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
            g2.setColor(Theme.alpha(accent, 0.14));
            g2.fill(rr);
            g2.setColor(Theme.alpha(accent, 0.38));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);

            float dotY = (h - 6f) / 2f;
            g2.setColor(Theme.alpha(accent, 0.35));
            g2.fill(new Ellipse2D.Float(7f, dotY - 1f, 8f, 8f));
            g2.setColor(accent);
            g2.fill(new Ellipse2D.Float(8f, dotY, 6f, 6f));

            g2.setFont(Fnt.get(Font.BOLD, 10f));
            g2.setColor(accent == MUTED ? TEXT : accent);
            FontMetrics fm = g2.getFontMetrics();
            String draw = text;
            int maxW = w - 24;
            if (fm.stringWidth(draw) > maxW) {
                while (draw.length() > 3 && fm.stringWidth(draw + "\u2026") > maxW) {
                    draw = draw.substring(0, draw.length() - 1);
                }
                draw += "\u2026";
            }
            g2.drawString(draw, 18, (h + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    private static final class StdinField extends JTextField {
        private boolean focused = false;
        StdinField() {
            setOpaque(false);
            setForeground(new Color(0xE2E8F0));
            setCaretColor(ACCENT);
            setSelectionColor(Theme.alpha(VIOLET, 0.35));
            setSelectedTextColor(Color.WHITE);
            setFont(new Font(MONO, Font.PLAIN, 12));
            setBorder(BorderFactory.createEmptyBorder(6, 26, 6, 12));
            addFocusListener(new FocusAdapter() {
                @Override public void focusGained(FocusEvent e) { focused = true; repaint(); }
                @Override public void focusLost(FocusEvent e) { focused = false; repaint(); }
            });
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 16f, 16f);
            g2.setColor(new Color(0x0D0C1D));
            g2.fill(rr);
            g2.setColor(focused ? Theme.alpha(ACCENT, 0.65) : new Color(255, 255, 255, 26));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);

            FontMetrics fm = g2.getFontMetrics(getFont());
            int baseY = (h + fm.getAscent() - fm.getDescent()) / 2;
            g2.setFont(new Font(MONO, Font.BOLD, 13));
            g2.setColor(ACCENT);
            g2.drawString("\u203A", 11, baseY);

            if (getText().isEmpty()) {
                g2.setFont(Fnt.get(Font.PLAIN, 11.5f));
                g2.setColor(new Color(0x475569));
                g2.drawString("Type program input and press Enter\u2026", 26, baseY);
            }
            g2.dispose();
            super.paintComponent(g);
        }
    }

    private static final class IdePill extends JButton {
        static final int GLASS = 0, CYAN = 1, PRIMARY = 2, VIOLET = 3, SUCCESS = 4, DANGER = 5, SUBTLE = 6;
        private int variant;
        private boolean hover = false;

        IdePill(String text, int variant) {
            super(text);
            this.variant = variant;
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setFont(Fnt.get(Font.BOLD, variant == SUBTLE ? 10f : 11f));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }

        void setVariant(int v) {
            this.variant = v;
            repaint();
        }

        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(getFont());
            int padX = variant == SUBTLE ? 16 : 22;
            int h = variant == SUBTLE ? 22 : 28;
            return new Dimension(fm.stringWidth(getText()) + padX, h);
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            float arc = variant == SUBTLE ? 12f : 16f;
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, arc, arc);
            Color border = new Color(255, 255, 255, hover ? 72 : 30);
            Color fg = TEXT;

            switch (variant) {
                case PRIMARY:
                    g2.setPaint(new LinearGradientPaint(0, 0, w, 0,
                            new float[]{0f, 1f},
                            new Color[]{new Color(0x38BDF8), new Color(0x6366F1)}));
                    g2.fill(rr);
                    if (hover) {
                        g2.setColor(new Color(255, 255, 255, 28));
                        g2.fill(rr);
                    }
                    border = new Color(255, 255, 255, hover ? 120 : 60);
                    fg = Color.WHITE;
                    break;
                case CYAN:
                    g2.setColor(Theme.alpha(ACCENT, hover ? 0.24 : 0.13));
                    g2.fill(rr);
                    border = Theme.alpha(ACCENT, hover ? 0.65 : 0.40);
                    fg = new Color(0xBAE6FD);
                    break;
                case VIOLET:
                    g2.setColor(Theme.alpha(ProtonIDE.VIOLET, hover ? 0.25 : 0.14));
                    g2.fill(rr);
                    border = Theme.alpha(ProtonIDE.VIOLET, hover ? 0.68 : 0.42);
                    fg = new Color(0xE9D5FF);
                    break;
                case SUCCESS:
                    g2.setColor(Theme.alpha(OK, 0.22));
                    g2.fill(rr);
                    border = Theme.alpha(OK, 0.72);
                    fg = new Color(0xA7F3D0);
                    break;
                case DANGER:
                    g2.setColor(Theme.alpha(ERR, hover ? 0.34 : 0.20));
                    g2.fill(rr);
                    border = Theme.alpha(ERR, hover ? 0.80 : 0.55);
                    fg = new Color(0xFFE4E6);
                    break;
                case SUBTLE:
                    g2.setColor(new Color(255, 255, 255, hover ? 20 : 8));
                    g2.fill(rr);
                    border = new Color(255, 255, 255, hover ? 44 : 18);
                    fg = hover ? TEXT : MUTED;
                    break;
                default:
                    g2.setColor(new Color(255, 255, 255, hover ? 24 : 13));
                    g2.fill(rr);
                    break;
            }
            g2.setColor(border);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);
            g2.setFont(getFont());
            g2.setColor(fg);
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(getText(), (w - fm.stringWidth(getText())) / 2,
                    (h + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    private static final class CloseCircleBtn extends JButton {
        private boolean hover = false;
        CloseCircleBtn() {
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setPreferredSize(new Dimension(28, 28));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            g2.setColor(hover ? Theme.alpha(ERR, 0.28) : new Color(255, 255, 255, 10));
            g2.fill(new Ellipse2D.Float(1, 1, w - 2, h - 2));
            g2.setColor(hover ? Theme.alpha(ERR, 0.65) : new Color(255, 255, 255, 24));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(new Ellipse2D.Float(1, 1, w - 2, h - 2));
            g2.setColor(hover ? new Color(0xFFE4E6) : MUTED);
            g2.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            float cx = w / 2f, cy = h / 2f;
            g2.draw(new Line2D.Float(cx - 4, cy - 4, cx + 4, cy + 4));
            g2.draw(new Line2D.Float(cx + 4, cy - 4, cx - 4, cy + 4));
            g2.dispose();
        }
    }

    /** Zero-dependency Tokyo-Night / Proton tokenizer for Java, JS/TS, Python, HTML, CSS, JSON & Shell. */
    private static final class SyntaxHighlighter {
        static final javax.swing.text.AttributeSet DEFAULT_ATTR = attr(0xE2E8F0, false);
        private static final javax.swing.text.AttributeSet KW_ATTR = attr(0xC084FC, false);
        private static final javax.swing.text.AttributeSet TYPE_ATTR = attr(0x38BDF8, false);
        private static final javax.swing.text.AttributeSet STR_ATTR = attr(0x34D399, false);
        private static final javax.swing.text.AttributeSet NUM_ATTR = attr(0xF59E0B, false);
        private static final javax.swing.text.AttributeSet CMT_ATTR = attr(0x64748B, true);
        private static final javax.swing.text.AttributeSet PUNCT_ATTR = attr(0x94A3B8, false);

        private static final Set<String> JAVA_JS_KW = Set.of(
                "abstract", "assert", "async", "await", "break", "case", "catch", "class", "const",
                "continue", "debugger", "default", "delete", "do", "else", "enum", "export", "extends",
                "final", "finally", "for", "from", "function", "if", "implements", "import", "in",
                "instanceof", "interface", "let", "module", "native", "new", "of", "package", "private",
                "protected", "public", "record", "return", "sealed", "static", "strictfp", "switch",
                "synchronized", "throw", "throws", "transient", "try", "typeof", "var", "void",
                "volatile", "while", "with", "yield", "def", "fn", "struct", "impl", "pub", "use",
                "match", "select", "where", "order", "group", "join", "create", "table", "insert",
                "update", "into", "values", "begin", "end", "as", "on", "and", "or", "not", "type");
        private static final Set<String> JAVA_JS_TYPES = Set.of(
                "boolean", "byte", "char", "double", "float", "int", "long", "short", "string",
                "number", "any", "unknown", "never", "object", "String", "Integer", "Long", "Double",
                "Boolean", "Object", "List", "Map", "Set", "ArrayList", "HashMap", "HashSet",
                "System", "Math", "Arrays", "Collections", "Optional", "Stream", "Future",
                "window", "document", "console", "Promise", "Array", "JSON", "fetch", "Override");
        private static final Set<String> JAVA_JS_CONST = Set.of(
                "true", "false", "null", "undefined", "NaN", "Infinity", "this", "super", "self");
        private static final Set<String> PY_KW = Set.of(
                "and", "as", "assert", "async", "await", "break", "case", "class", "continue",
                "def", "del", "elif", "else", "except", "finally", "for", "from", "global",
                "if", "import", "in", "is", "lambda", "match", "nonlocal", "not", "or", "pass",
                "raise", "return", "try", "while", "with", "yield");
        private static final Set<String> PY_BUILTINS = Set.of(
                "print", "len", "range", "str", "int", "float", "bool", "list", "dict", "set",
                "tuple", "open", "enumerate", "zip", "map", "filter", "sum", "min", "max",
                "abs", "round", "sorted", "reversed", "isinstance", "type", "self", "cls", "super",
                "Exception", "ValueError", "TypeError", "RuntimeError");
        private static final Set<String> PY_CONST = Set.of("True", "False", "None");
        private static final Set<String> SH_KW = Set.of(
                "if", "then", "else", "elif", "fi", "for", "do", "done", "while", "until", "case",
                "esac", "in", "function", "return", "export", "local", "echo", "printf", "exit",
                "param", "foreach", "switch", "try", "catch", "finally", "throw", "set", "cd", "ls");

        static final class Span {
            final int start, end;
            final javax.swing.text.AttributeSet attr;
            Span(int start, int end, javax.swing.text.AttributeSet attr) {
                this.start = start;
                this.end = end;
                this.attr = attr;
            }
        }

        private static javax.swing.text.AttributeSet attr(int rgb, boolean italic) {
            javax.swing.text.SimpleAttributeSet a = new javax.swing.text.SimpleAttributeSet();
            javax.swing.text.StyleConstants.setForeground(a, new Color(rgb));
            if (italic) javax.swing.text.StyleConstants.setItalic(a, true);
            return a;
        }

        static List<Span> tokenize(String text, String lang, String fileName) {
            List<Span> out = new ArrayList<>();
            if (text == null || text.isEmpty()) return out;
            String ext = extOf(fileName);
            String l = lang == null ? "" : lang.toLowerCase(Locale.ROOT);
            if ("html".equals(ext) || "htm".equals(ext) || "xml".equals(ext) || "svg".equals(ext)
                    || l.contains("html") || l.contains("xml")) {
                tokenizeHtml(text, 0, text.length(), out);
            } else if ("css".equals(ext) || "scss".equals(ext) || l.contains("css")) {
                tokenizeCss(text, 0, text.length(), out);
            } else if ("py".equals(ext) || l.contains("python")) {
                tokenizePython(text, 0, text.length(), out);
            } else if ("json".equals(ext) || l.contains("json")) {
                tokenizeJson(text, 0, text.length(), out);
            } else if ("sh".equals(ext) || "bash".equals(ext) || "ps1".equals(ext)
                    || l.contains("bash") || l.contains("shell") || l.contains("powershell")) {
                tokenizeShell(text, 0, text.length(), out);
            } else {
                tokenizeCLike(text, 0, text.length(), out);
            }
            return out;
        }

        private static void tokenizeHtml(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                if (s.startsWith("<!--", i)) {
                    int close = s.indexOf("-->", i + 4);
                    int to = (close < 0 || close + 3 > end) ? end : close + 3;
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                    continue;
                }
                char c = s.charAt(i);
                if (c == '<') {
                    int openStart = i;
                    int p = i + 1;
                    boolean closing = (p < end && s.charAt(p) == '/');
                    if (closing) p++;
                    if (p < end && s.charAt(p) == '!') {
                        int gt = s.indexOf('>', p);
                        int to = (gt < 0 || gt + 1 > end) ? end : gt + 1;
                        out.add(new Span(openStart, to, KW_ATTR));
                        i = to;
                        continue;
                    }
                    out.add(new Span(openStart, p, PUNCT_ATTR));
                    int tagStart = p;
                    while (p < end && isTagChar(s.charAt(p))) p++;
                    String tagName = s.substring(tagStart, p).toLowerCase(Locale.ROOT);
                    if (p > tagStart) out.add(new Span(tagStart, p, KW_ATTR));
                    while (p < end && s.charAt(p) != '>') {
                        char tc = s.charAt(p);
                        if (Character.isWhitespace(tc)) { p++; continue; }
                        if (tc == '/' && p + 1 < end && s.charAt(p + 1) == '>') {
                            out.add(new Span(p, p + 2, PUNCT_ATTR));
                            p += 2;
                            break;
                        }
                        if (tc == '"' || tc == '\'') {
                            int q = scanQuote(s, p, end, tc);
                            out.add(new Span(p, q, STR_ATTR));
                            p = q;
                        } else if (tc == '=') {
                            out.add(new Span(p, p + 1, PUNCT_ATTR));
                            p++;
                        } else if (isTagChar(tc)) {
                            int a0 = p;
                            while (p < end && isTagChar(s.charAt(p))) p++;
                            out.add(new Span(a0, p, TYPE_ATTR));
                        } else {
                            out.add(new Span(p, p + 1, PUNCT_ATTR));
                            p++;
                        }
                    }
                    if (p < end && s.charAt(p) == '>') {
                        out.add(new Span(p, p + 1, PUNCT_ATTR));
                        p++;
                    }
                    i = p;
                    if (!closing && ("style".equals(tagName) || "script".equals(tagName))) {
                        String endTag = "</" + tagName;
                        int closeIdx = indexOfIgnoreCase(s, endTag, i, end);
                        int bodyEnd = closeIdx < 0 ? end : closeIdx;
                        if (bodyEnd > i) {
                            if ("style".equals(tagName)) tokenizeCss(s, i, bodyEnd, out);
                            else tokenizeCLike(s, i, bodyEnd, out);
                        }
                        i = bodyEnd;
                    }
                } else if (c == '&') {
                    int semi = i + 1;
                    while (semi < end && semi - i < 10 && Character.isLetterOrDigit(s.charAt(semi))) semi++;
                    if (semi < end && s.charAt(semi) == ';') {
                        out.add(new Span(i, semi + 1, NUM_ATTR));
                        i = semi + 1;
                    } else {
                        i++;
                    }
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeCss(String s, int start, int end, List<Span> out) {
            int i = start;
            boolean inBlock = false;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '/' && i + 1 < end && s.charAt(i + 1) == '*') {
                    int close = s.indexOf("*/", i + 2);
                    int to = (close < 0 || close + 2 > end) ? end : close + 2;
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '"' || c == '\'') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '#' && i + 1 < end && isHex(s.charAt(i + 1))) {
                    int p = i + 1;
                    while (p < end && isHex(s.charAt(p))) p++;
                    out.add(new Span(i, p, inBlock ? STR_ATTR : TYPE_ATTR));
                    i = p;
                } else if (c == '@') {
                    int p = i + 1;
                    while (p < end && isTagChar(s.charAt(p))) p++;
                    out.add(new Span(i, p, KW_ATTR));
                    i = p;
                } else if (c == '{') {
                    inBlock = true;
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else if (c == '}') {
                    inBlock = false;
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else if (Character.isDigit(c) || (c == '.' && i + 1 < end && Character.isDigit(s.charAt(i + 1)))) {
                    int p = scanCssNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c) || c == '-' || c == '_') {
                    int p = i + 1;
                    while (p < end && (isTagChar(s.charAt(p)) || s.charAt(p) == '_')) p++;
                    int peek = p;
                    while (peek < end && s.charAt(peek) == ' ') peek++;
                    if (inBlock && peek < end && s.charAt(peek) == ':') {
                        out.add(new Span(i, p, TYPE_ATTR));
                    } else if (!inBlock) {
                        out.add(new Span(i, p, KW_ATTR));
                    } else if (p < end && s.charAt(p) == '(') {
                        out.add(new Span(i, p, TYPE_ATTR));
                    }
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizePython(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '#') {
                    int to = scanLineEnd(s, i, end);
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if ((c == '"' || c == '\'') && i + 2 < end && s.charAt(i + 1) == c && s.charAt(i + 2) == c) {
                    String triple = c == '"' ? "\"\"\"" : "'''";
                    int close = s.indexOf(triple, i + 3);
                    int to = (close < 0 || close + 3 > end) ? end : close + 3;
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '"' || c == '\'') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '@') {
                    int p = i + 1;
                    while (p < end && (Character.isJavaIdentifierPart(s.charAt(p)) || s.charAt(p) == '.')) p++;
                    out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (Character.isDigit(c)) {
                    int p = scanNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c) || c == '_') {
                    int p = scanIdent(s, i, end);
                    String word = s.substring(i, p);
                    if (PY_KW.contains(word)) out.add(new Span(i, p, KW_ATTR));
                    else if (PY_CONST.contains(word)) out.add(new Span(i, p, NUM_ATTR));
                    else if (PY_BUILTINS.contains(word) || Character.isUpperCase(word.charAt(0)))
                        out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeJson(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '"') {
                    int to = scanQuote(s, i, end, '"');
                    int p = to;
                    while (p < end && Character.isWhitespace(s.charAt(p))) p++;
                    out.add(new Span(i, to, (p < end && s.charAt(p) == ':') ? TYPE_ATTR : STR_ATTR));
                    i = to;
                } else if (Character.isDigit(c) || (c == '-' && i + 1 < end && Character.isDigit(s.charAt(i + 1)))) {
                    int p = scanNumber(s, c == '-' ? i + 1 : i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c)) {
                    int p = scanIdent(s, i, end);
                    String w = s.substring(i, p);
                    if ("true".equals(w) || "false".equals(w) || "null".equals(w))
                        out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeShell(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '#') {
                    int to = scanLineEnd(s, i, end);
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '"' || c == '\'') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '$') {
                    int p = i + 1;
                    if (p < end && s.charAt(p) == '{') {
                        while (p < end && s.charAt(p) != '}') p++;
                        if (p < end) p++;
                    } else {
                        while (p < end && (Character.isLetterOrDigit(s.charAt(p)) || s.charAt(p) == '_')) p++;
                    }
                    out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (Character.isDigit(c)) {
                    int p = scanNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c) || c == '_') {
                    int p = scanIdent(s, i, end);
                    String w = s.substring(i, p);
                    if (SH_KW.contains(w)) out.add(new Span(i, p, KW_ATTR));
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeCLike(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '/' && i + 1 < end && s.charAt(i + 1) == '/') {
                    int to = scanLineEnd(s, i, end);
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '/' && i + 1 < end && s.charAt(i + 1) == '*') {
                    int close = s.indexOf("*/", i + 2);
                    int to = (close < 0 || close + 2 > end) ? end : close + 2;
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '"' || c == '\'' || c == '`') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '@') {
                    int p = i + 1;
                    while (p < end && Character.isJavaIdentifierPart(s.charAt(p))) p++;
                    out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (Character.isDigit(c)) {
                    int p = scanNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isJavaIdentifierStart(c)) {
                    int p = scanIdent(s, i, end);
                    String w = s.substring(i, p);
                    if (JAVA_JS_KW.contains(w)) out.add(new Span(i, p, KW_ATTR));
                    else if (JAVA_JS_CONST.contains(w)) out.add(new Span(i, p, NUM_ATTR));
                    else if (JAVA_JS_TYPES.contains(w) || Character.isUpperCase(w.charAt(0)))
                        out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static int scanQuote(String s, int i, int end, char quote) {
            int p = i + 1;
            while (p < end) {
                char ch = s.charAt(p);
                if (ch == '\\') { p += 2; continue; }
                if (ch == quote) return p + 1;
                if (quote != '`' && (ch == '\n' || ch == '\r')) return p;
                p++;
            }
            return end;
        }

        private static int scanLineEnd(String s, int i, int end) {
            int nl = s.indexOf('\n', i);
            return (nl < 0 || nl > end) ? end : nl;
        }

        private static int scanNumber(String s, int i, int end) {
            int p = i + 1;
            if (p < end && (s.charAt(p) == 'x' || s.charAt(p) == 'X' || s.charAt(p) == 'b' || s.charAt(p) == 'B')) p++;
            while (p < end) {
                char ch = s.charAt(p);
                if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '.') p++;
                else break;
            }
            return p;
        }

        private static int scanCssNumber(String s, int i, int end) {
            int p = i + 1;
            while (p < end && (Character.isDigit(s.charAt(p)) || s.charAt(p) == '.')) p++;
            while (p < end && (Character.isLetter(s.charAt(p)) || s.charAt(p) == '%')) p++;
            return p;
        }

        private static int scanIdent(String s, int i, int end) {
            int p = i + 1;
            while (p < end && Character.isJavaIdentifierPart(s.charAt(p))) p++;
            return p;
        }

        private static int indexOfIgnoreCase(String hay, String needle, int from, int limit) {
            int max = Math.min(limit, hay.length()) - needle.length();
            for (int i = from; i <= max; i++) {
                if (hay.regionMatches(true, i, needle, 0, needle.length())) return i;
            }
            return -1;
        }

        private static boolean isTagChar(char c) {
            return Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == ':';
        }
        private static boolean isHex(char c) {
            return Character.isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
        }
        private static boolean isPunct(char c) {
            return "{}()[];,.:<>/=+-*%!&|^~?".indexOf(c) >= 0;
        }
    }

    /** Code pane that paints obsidian backdrop, active caret highlight, and full-width diff rows. */
    private final class CodePane extends JTextPane {
        final Set<Integer> addRows = new HashSet<>();
        final Set<Integer> delRows = new HashSet<>();
        final List<Character> rowKinds = new ArrayList<>();

        CodePane() { setOpaque(false); }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setColor(ED_BG);
                g2.fillRect(0, 0, getWidth(), getHeight());
                paintCaretLine(g2);
                for (int row : delRows) shade(g2, row, DEL_BG, DEL_FG);
                for (int row : addRows) shade(g2, row, ADD_BG, ADD_FG);
            } finally {
                g2.dispose();
            }
            super.paintComponent(g);
        }

        private void paintCaretLine(Graphics2D g2) {
            try {
                int pos = getCaretPosition();
                javax.swing.text.Element root = getDocument().getDefaultRootElement();
                int row = root.getElementIndex(pos);
                if (delRows.contains(row) || addRows.contains(row)) return;
                Rectangle2D r = modelToView2D(root.getElement(row).getStartOffset());
                if (r == null) return;
                int y = (int) Math.floor(r.getY());
                int h = Math.max(1, (int) Math.ceil(r.getHeight()));
                g2.setColor(new Color(139, 92, 246, 18));
                g2.fillRect(0, y, getWidth(), h);
            } catch (Throwable ignored) {}
        }

        private void shade(Graphics2D g2, int row, Color fill, Color bar) {
            try {
                javax.swing.text.Element root = getDocument().getDefaultRootElement();
                if (row < 0 || row >= root.getElementCount()) return;
                int off = root.getElement(row).getStartOffset();
                Rectangle2D r = modelToView2D(off);
                if (r == null) return;
                int y = (int) Math.floor(r.getY());
                int h = Math.max(1, (int) Math.ceil(r.getHeight()));
                g2.setColor(fill);
                g2.fillRect(0, y, getWidth(), h);
                g2.setColor(Theme.alpha(bar, 0.55));
                g2.fillRect(0, y, 3, h);
            } catch (Throwable ignored) {}
        }
    }
}

/* =============================================================== */
/*  CORNER MINI-ORB COMPANION HUD (Picture-in-Picture Task Mode)   */
/* =============================================================== */

@SuppressWarnings("serial")
class MiniCompanionOverlay extends JWindow {
    static final int SIZE = 150;

    private final S s;
    private final OrbPanel miniOrb;
    private final javax.swing.Timer miniTicker;
    private final Runnable onAbort;

    MiniCompanionOverlay(Window owner, S s, Runnable onAbort) {
        super(owner);
        this.s = s;
        this.onAbort = onAbort;
        setAlwaysOnTop(true);
        // Never steal keyboard focus from the app PROTON is driving.
        setFocusableWindowState(false);
        setBackground(new Color(0, 0, 0, 0));
        setSize(SIZE, SIZE);
        setLayout(new BorderLayout());

        miniOrb = new OrbPanel(s);
        miniOrb.setOpaque(false);
        add(miniOrb, BorderLayout.CENTER);

        MouseAdapter abort = new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                Runnable r = MiniCompanionOverlay.this.onAbort;
                if (r != null) r.run();
            }
        };
        addMouseListener(abort);
        miniOrb.addMouseListener(abort);

        miniTicker = new javax.swing.Timer(16, e -> {
            if (isVisible()) miniOrb.repaint();
        });
        miniTicker.setCoalesce(true);
        miniTicker.start();

        positionBottomRight();
    }

    void positionBottomRight() {
        try {
            Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
            int pad = 24;
            int x = scr.width - SIZE - pad;
            int y = scr.height - SIZE - pad - 48; // clamped above Windows taskbar
            if (x < 0) x = 0;
            if (y < 0) y = 0;
            setLocation(x, y);
        } catch (Throwable ignored) {}
    }

    void showOverlay() {
        positionBottomRight();
        setVisible(true);
        miniOrb.repaint();
    }

    void hideOverlay() {
        setVisible(false);
    }

    void disposeOverlay() {
        try { miniTicker.stop(); } catch (Throwable ignored) {}
        try { dispose(); } catch (Throwable ignored) {}
    }
}

@SuppressWarnings("serial")
class StatusPanel extends JPanel {
    private final S s;
    private static final int N = 46;
    private final float[] scales = new float[N];

    StatusPanel(S s) {
        this.s = s;
        setOpaque(false);
        setPreferredSize(new Dimension(100, 68));
        for (int i = 0; i < N; i++) scales[i] = 0.06f;
    }

    private void updateBars() {
        float lvl = s.level;
        float tp  = s.thinkPhase;
        double tt = s.thinkTime;
        float mid = (N - 1) / 2f;
        for (int i = 0; i < N; i++) {
            float d = Math.abs(i - mid) / mid;
            float c = 1 - d * d;
            float goal;
            if (tp > 0.15f) {
                double travel = 0.5 + 0.5 * Math.sin(tt * 2.4 - d * 3.2);
                goal = (float)(0.14 + tp * 0.42 * (0.35 + c * 0.75) * (0.55 + travel * 0.45));
            } else if (lvl > 0.004f) {
                double wob = 0.55 + 0.45 * Math.sin(s.noiseT * 4.4 + i * 0.72) *
                                         Math.cos(s.noiseT * 2.1 - i * 0.31);
                goal = (float)(0.06 + lvl * (0.22 + c * 0.88) * (0.48 + wob * 0.52));
                if (goal > 1f) goal = 1f;
            } else {
                goal = 0.055f;
            }
            scales[i] += (goal - scales[i]) * 0.26f;
        }
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        updateBars();
        int w = getWidth();
        float tp = s.thinkPhase;
        // Kinetic morph: peripheral chrome cross-fades as the window compresses.
        float fade = 1f - s.morphProgress;
        if (fade <= 0.01f) { g2.dispose(); return; }
        if (fade < 1f) g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, fade));

        int barW = 3, gap = 3;
        int totalW = N * barW + (N - 1) * gap;
        int startX = (w - totalW) / 2;
        int waveH = 30;
        int midY = waveH / 2;
        float maxH = waveH * 0.94f;

        Color cTop = Theme.mix(new Color(0xFF8CE0), new Color(0x8CE9FF), tp);
        Color cMid = Theme.mix(new Color(0xA855F7), new Color(0x5AA7FF), tp);
        Color cBot = Theme.mix(new Color(0x2B6BFF), new Color(0x3D6BFF), tp);

        for (int i = 0; i < N; i++) {
            float sc = scales[i];
            float bh = Math.max(2.5f, maxH * sc);
            float x = startX + i * (barW + gap);
            float y = midY - bh / 2f;
            LinearGradientPaint bg = new LinearGradientPaint(
                new Point2D.Float(0, y), new Point2D.Float(0, y + bh),
                new float[]{0f, 0.46f, 1f},
                new Color[]{cTop, cMid, cBot});
            g2.setPaint(bg);
            g2.fill(new RoundRectangle2D.Float(x, y, barW, bh, barW, barW));
        }

        String hintText;
        Color hintCol;
        if (tp > 0.4f) {
            hintText = "Deep reasoning \u2014 analysing context and options";
            hintCol  = new Color(0x7CC4FF);
        } else if (s.micActive) {
            if (!s.micLive)       hintText = "Starting microphone\u2026";
            else if (s.micHeard)  hintText = "Hearing you \u2014 pause and I'll respond";
            else                  hintText = "Listening \u2014 go ahead, I'll respond when you pause";
            hintCol = new Color(0xB98BFF);
        } else if (s.speaking) {
            hintText = "Speaking \u2014 tap the microphone to interrupt";
            hintCol  = new Color(0xB98BFF);
        } else {
            hintText = "Tap the microphone and speak, or press / to type";
            hintCol  = Theme.TEXT3;
        }
        Font hf = Fnt.get(Font.PLAIN, 12.5f);
        g2.setFont(hf);
        FontMetrics hfm = g2.getFontMetrics();
        int hy = waveH + 12 + hfm.getAscent();
        if (s.hintAlpha > 0.01f) {
            g2.setColor(Theme.alpha(hintCol, s.hintAlpha));
            g2.drawString(hintText, (w - hfm.stringWidth(hintText)) / 2, hy);
        }

        if (s.transcriptAlpha > 0.01f && s.transcript != null && !s.transcript.isEmpty()) {
            Font tf = Fnt.get(Font.ITALIC, 12.5f);
            g2.setFont(tf);
            FontMetrics tfm = g2.getFontMetrics();
            int maxW = Math.min(w - 40, 720);
            String txt = s.transcript;
            if (tfm.stringWidth(txt) > maxW) {
                while (txt.length() > 4 && tfm.stringWidth(txt + "\u2026") > maxW)
                    txt = txt.substring(0, txt.length() - 1);
                txt = txt + "\u2026";
            }
            g2.setColor(Theme.alpha(new Color(0x8F8FAE), s.transcriptAlpha));
            g2.drawString(txt, (w - tfm.stringWidth(txt)) / 2,
                          waveH + 12 + tfm.getAscent());
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class DockPanel extends JPanel {
    private final S s;
    final ComposerPanel composer;
    private static final int COMPOSER_H = 56, TOP_PAD = 14;

    DockPanel(S s) {
        this.s = s;
        setOpaque(false);
        setLayout(null);
        setPreferredSize(new Dimension(100, 112));
        composer = new ComposerPanel(s);
        add(composer);
    }

    public void doLayout() {
        int w = getWidth();
        float e = s.composerExpand;
        int targetW = Math.round(340 + (770 - 340) * e);
        targetW = Math.min(targetW, w - 48);
        if (targetW < 200) targetW = Math.min(200, w - 20);
        int cx = (w - targetW) / 2;
        composer.setBounds(cx, TOP_PAD, targetW, COMPOSER_H);
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        // Kinetic morph: peripheral chrome cross-fades as the window compresses.
        float fade = 1f - s.morphProgress;
        if (fade <= 0.01f) { g2.dispose(); return; }
        if (fade < 1f) g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, fade));
        Rectangle b = composer.getBounds();
        int mx = b.x, my = b.y + b.height + 10, mw = b.width;
        g2.setColor(new Color(255, 255, 255, 14));
        g2.fill(new RoundRectangle2D.Float(mx, my, mw, 2, 2, 2));
        float mv = Math.min(1f, s.level * 1.5f + s.thinkPhase * 0.42f);
        if (mv > 0.004f) {
            int fw = Math.max(1, (int)(mw * mv));
            Color c1 = Theme.mix(new Color(0x2B6BFF), new Color(0x8CE9FF), s.thinkPhase);
            Color c2 = Theme.mix(new Color(0xFF4DD0), new Color(0x5AA7FF), s.thinkPhase);
            LinearGradientPaint lg = new LinearGradientPaint(
                new Point2D.Float(mx, 0), new Point2D.Float(mx + mw, 0),
                new float[]{0f, 1f}, new Color[]{c1, c2});
            g2.setPaint(lg);
            g2.fill(new RoundRectangle2D.Float(mx, my, fw, 2, 2, 2));
        }

        String[] parts = {"Click the mic to talk", "Press / to type", "Esc to close"};
        Font f = Fnt.get(Font.PLAIN, 11.5f);
        g2.setFont(f);
        FontMetrics fm = g2.getFontMetrics();
        int gap = 16;
        int totalT = gap * (parts.length - 1);
        for (String p : parts) totalT += fm.stringWidth(p);
        int tx = (getWidth() - totalT) / 2;
        int ty = my + 22;
        g2.setColor(new Color(0x4E5068));
        for (String p : parts) {
            g2.drawString(p, tx, ty);
            tx += fm.stringWidth(p) + gap;
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class ComposerPanel extends JPanel {
    private final S s;
    final JTextField input;
    final IconButton attach;
    final IconButton deep;
    final IconButton mic;
    final SendButton send;

    ComposerPanel(S s) {
        this.s = s;
        setOpaque(false);
        setLayout(null);

        input = new JTextField();
        input.setOpaque(false);
        input.setBorder(null);
        input.setForeground(Theme.TEXT);
        input.setCaretColor(new Color(0xC9A0FF));
        input.setFont(Fnt.get(Font.PLAIN, 14f));
        input.setSelectionColor(new Color(168, 85, 247, 90));
        input.setSelectedTextColor(Color.WHITE);
        add(input);

        input.addFocusListener(new FocusAdapter() {
            public void focusGained(FocusEvent e) { setExpanded(true); }
            public void focusLost(FocusEvent e) {
                if (!input.getText().isEmpty()) return;
                javax.swing.Timer t = new javax.swing.Timer(180, ev -> {
                    if (!input.hasFocus() && input.getText().isEmpty()) setExpanded(false);
                });
                t.setRepeats(false);
                t.start();
            }
        });
        input.addActionListener(e -> submitAndClose());

        attach = new IconButton(Icons::clip,  16, 1.7f, true, false);
        deep   = new IconButton(Icons::spark, 16, 1.7f, true, false);
        mic    = new IconButton(Icons::mic,   17, 1.8f, true, false);
        send   = new SendButton(this::submitAndClose);
        attach.setAlpha(0f);
        deep.setAlpha(0f);
        send.alpha = 0f;

        attach.setOnClick(() -> input.requestFocusInWindow());
        deep.setOnClick(() -> {
            Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
            if (w instanceof ProtonFrame) ((ProtonFrame) w).toggleThinking();
        });
        mic.setOnClick(() -> {
            Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
            if (w instanceof ProtonFrame) ((ProtonFrame) w).toggleMic();
        });

        add(attach); add(deep); add(mic); add(send);

        addMouseListener(new MouseAdapter() {
            public void mousePressed(MouseEvent e) {
                if (e.getSource() == ComposerPanel.this) input.requestFocusInWindow();
            }
        });
    }

    void setExpanded(boolean on) {
        Window w = SwingUtilities.getWindowAncestor(this);
        if (w instanceof ProtonFrame) ((ProtonFrame) w).s.composerExpanded = on;
    }

    private void submitAndClose() {
        String v = input.getText();
        if (v == null || v.trim().isEmpty()) return;
        input.setText("");
        Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
        if (w instanceof ProtonFrame) {
            ((ProtonFrame) w).submitQuery(v);
            ((ProtonFrame) w).collapseComposer();
        }
    }

    public void doLayout() {
        int w = getWidth(), h = getHeight();
        if (w < 10 || h < 10) return;
        float e = s.composerExpand;
        float aLead = e;
        attach.setAlpha(aLead);
        deep.setAlpha(aLead);
        send.alpha = e;
        boolean showLead = aLead > 0.02f;
        attach.setVisible(showLead);
        deep.setVisible(showLead);

        int padL = 9, padR = 8;
        int leadW = Math.round(78 * e);
        int sendW = Math.round(84 * e);
        int micD = 40;
        int rightW = micD + (sendW > 0 ? 6 + sendW : 0);
        int inputX = padL + leadW + (leadW > 0 ? 4 : 6);
        int inputW = w - padR - rightW - inputX;
        if (inputW < 40) inputW = 40;
        int inputH = 26;
        input.setBounds(inputX, (h - inputH) / 2, inputW, inputH);

        int by = (h - 38) / 2;
        attach.setBounds(padL, by, 38, 38);
        deep.setBounds(padL + 40, by, 38, 38);

        int micX = w - padR - rightW;
        mic.setBounds(micX, (h - micD) / 2, micD, micD);
        if (sendW > 0) send.setBounds(w - padR - sendW, (h - 36) / 2, sendW, 36);
        else           send.setBounds(w - padR, (h - 36) / 2, 0, 36);
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();
        float e = s.composerExpand;
        float tp = s.thinkPhase;
        // Kinetic morph: peripheral chrome cross-fades as the window compresses.
        float fade = 1f - s.morphProgress;
        if (fade <= 0.01f) { g2.dispose(); return; }
        if (fade < 1f) g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, fade));

        if (e > 0.05f || tp > 0.05f) {
            int gxA = (int)(e * 26 + tp * 22);
            if (gxA > 0) {
                Color gc = Theme.mix(new Color(168, 85, 247), new Color(90, 167, 255), tp);
                g2.setColor(new Color(gc.getRed(), gc.getGreen(), gc.getBlue(), gxA));
                g2.setStroke(new BasicStroke(3f));
                g2.draw(new RoundRectangle2D.Float(-2.5f, -2.5f, w + 5, h + 5, h + 5, h + 5));
            }
        }

        RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1, h - 1, h, h);
        int bgA = (int)(13 + 5 * e + 4 * tp);
        g2.setColor(new Color(255, 255, 255, bgA));
        g2.fill(rr);

        Color b1 = new Color(255, 255, 255, 24);
        Color b2 = new Color(168, 85, 247, 92);
        Color b3 = new Color(90, 167, 255, 108);
        Color bMid = Theme.mix(b1, b2, e);
        Color bCol = Theme.mix(bMid, b3, tp);
        g2.setColor(bCol);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(rr);

        g2.setColor(new Color(255, 255, 255, 18));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(new Arc2D.Double(6, 1.5, w - 12, h - 3, 20, 140, Arc2D.OPEN));
        g2.dispose();
    }
}

/* =============================================================== */
/*  UI AUTOMATION -- exact on-screen element positions (Windows)   */
/* =============================================================== */

/**
 * Reads the real accessibility tree of the foreground window (PowerPoint, Word, Chrome, Settings,
 * desktop icons ...). Gives exact names and rectangles, so Proton does not have to guess pixels.
 * Java Swing apps (BlueJ) expose almost nothing; those fall back to vision automatically.
 */
final class UiaScanner {
    static final Set<String> INTERACTIVE = new HashSet<>(Arrays.asList(
        "Button", "MenuItem", "TabItem", "ListItem", "Hyperlink", "CheckBox", "RadioButton", "ComboBox",
        "SplitButton", "Edit", "Document", "DataItem", "TreeItem", "MenuBar", "Menu"));

    static final class El {
        int idx; String type = "", name = ""; Rectangle r = new Rectangle();
        int cx() { return r.x + r.width / 2; }
        int cy() { return r.y + r.height / 2; }
    }
    static final class Scan {
        String proc = "", title = ""; Rectangle win; List<El> els = new ArrayList<>();
        long at = System.currentTimeMillis();
        ProtonMemory.Fg toFg() {
            ProtonMemory.Fg f = new ProtonMemory.Fg();
            f.proc = proc; f.title = title; f.rect = win;
            return f;
        }
    }
    static final class Cand { El e; double score; }

    private static volatile Scan cache;
    private static final Map<String, Long> poorUntil = new HashMap<>();

    static boolean isPoor(String key) {
        if (key == null) return false;
        synchronized (poorUntil) {
            Long t = poorUntil.get(key);
            return t != null && t > System.currentTimeMillis();
        }
    }
    static void markPoor(String key) {
        if (key == null || key.isEmpty()) return;
        synchronized (poorUntil) { poorUntil.put(key, System.currentTimeMillis() + 600000L); }
    }
    static void invalidate() { cache = null; }

    static synchronized Scan scan(long maxAgeMs) {
        if (!Brain.isWin()) return null;
        Scan c = cache;
        if (c != null && System.currentTimeMillis() - c.at <= maxAgeMs) return c;
        Scan sc = run();
        cache = sc;
        return sc;
    }

    private static Scan run() {
        try {
            String script = String.join("\n",
                "$ErrorActionPreference='SilentlyContinue'",
                "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8",
                "Add-Type -AssemblyName UIAutomationClient",
                "Add-Type -AssemblyName UIAutomationTypes",
                "Add-Type -AssemblyName System.Windows.Forms",
                "Add-Type @\"",
                "using System;",
                "using System.Runtime.InteropServices;",
                "public class UFG {",
                "  [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow();",
                "  [DllImport(\"user32.dll\")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);",
                "}",
                "\"@",
                "$AE = [System.Windows.Automation.AutomationElement]",
                "$scr = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds",
                "Write-Output (\"SCR|\" + $scr.Width + \"|\" + $scr.Height)",
                "$h = [UFG]::GetForegroundWindow()",
                "$procId = [uint32]0",
                "[void][UFG]::GetWindowThreadProcessId($h, [ref]$procId)",
                "$pn = (Get-Process -Id $procId).ProcessName",
                "$root = $AE::FromHandle($h)",
                "if ($root -eq $null) { exit }",
                "$rr = $root.Current.BoundingRectangle",
                "Write-Output (\"WIN|\" + $pn + \"|\" + ($root.Current.Name -replace '[\\r\\n|]',' ') + \"|\" + [int]$rr.Left + \"|\" + [int]$rr.Top + \"|\" + [int]$rr.Right + \"|\" + [int]$rr.Bottom)",
                "$cr = New-Object System.Windows.Automation.CacheRequest",
                "$cr.Add($AE::NameProperty)",
                "$cr.Add($AE::BoundingRectangleProperty)",
                "$cr.Add($AE::ControlTypeProperty)",
                "$cr.TreeScope = [System.Windows.Automation.TreeScope]::Element",
                "$cond = New-Object System.Windows.Automation.PropertyCondition($AE::IsOffscreenProperty, $false)",
                "$scope = $cr.Activate()",
                "$all = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $cond)",
                "$n = 0",
                "foreach ($e in $all) {",
                "  $c = $e.Cached",
                "  $nm = $c.Name",
                "  if ([string]::IsNullOrWhiteSpace($nm)) { continue }",
                "  $b = $c.BoundingRectangle",
                "  if ($b.IsEmpty -or $b.Width -lt 4 -or $b.Height -lt 4) { continue }",
                "  $t = $c.ControlType.ProgrammaticName.Replace('ControlType.','')",
                "  Write-Output (\"EL|\" + $t + \"|\" + ($nm -replace '[\\r\\n|]',' ') + \"|\" + [int]$b.Left + \"|\" + [int]$b.Top + \"|\" + [int]$b.Right + \"|\" + [int]$b.Bottom)",
                "  $n++",
                "  if ($n -ge 800) { break }",
                "}",
                "$scope.Dispose()");
            ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", "-");
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            try (OutputStream os = p.getOutputStream()) { os.write(script.getBytes(StandardCharsets.UTF_8)); }
            Thread wd = new Thread(() -> {
                try { if (!p.waitFor(18, TimeUnit.SECONDS)) p.destroyForcibly(); } catch (Exception ignored) {}
            });
            wd.setDaemon(true);
            wd.start();
            String out = Brain.readStr(p.getInputStream());

            double scale = 1.0;
            Scan s = new Scan();
            boolean gotWin = false;
            for (String line : out.split("\\r?\\n")) {
                try {
                    if (line.startsWith("SCR|")) {
                        String[] a = line.split("\\|");
                        double pw = Double.parseDouble(a[1].trim());
                        if (pw > 100) {
                            Rectangle jb = GraphicsEnvironment.getLocalGraphicsEnvironment()
                                    .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
                            scale = jb.width / pw;
                            if (Math.abs(scale - 1.0) < 0.03) scale = 1.0;
                        }
                    } else if (line.startsWith("WIN|")) {
                        String[] a = line.split("\\|", 7);
                        s.proc = a[1].trim();
                        s.title = a[2].trim();
                        s.win = rect(a, 3, scale);
                        gotWin = true;
                    } else if (line.startsWith("EL|")) {
                        String[] a = line.split("\\|", 7);
                        El e = new El();
                        e.type = a[1].trim();
                        e.name = a[2].trim();
                        e.r = rect(a, 3, scale);
                        e.idx = s.els.size();
                        s.els.add(e);
                    }
                } catch (Throwable ignored) {}
            }
            if (!gotWin) return null;
            if (s.win == null || s.win.width < 120 || s.win.height < 40) s.win = null;
            if (s.els.size() < 8) markPoor(ProtonMemory.keyFor(s.proc, s.title));
            return s;
        } catch (Throwable t) { return null; }
    }

    private static Rectangle rect(String[] a, int at, double scale) {
        int l = (int) Math.round(Integer.parseInt(a[at].trim()) * scale);
        int t = (int) Math.round(Integer.parseInt(a[at + 1].trim()) * scale);
        int r = (int) Math.round(Integer.parseInt(a[at + 2].trim()) * scale);
        int b = (int) Math.round(Integer.parseInt(a[at + 3].trim()) * scale);
        return new Rectangle(l, t, Math.max(0, r - l), Math.max(0, b - t));
    }

    /* ------------------------------ matching ------------------------------ */

    static String norm(String s) {
        return (s == null ? "" : s).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N} ]", " ").replaceAll("\\s+", " ").trim();
    }

    static Set<String> toks(String n) {
        Set<String> out = new HashSet<>();
        for (String t : n.split(" ")) if (t.length() >= 2 && !ProtonMemory.STOP.contains(t)) out.add(t);
        return out;
    }

    /** The words that actually name the target: the quoted text, else the description minus context words. */
    static String core(String desc) {
        if (desc == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("['\"]([^'\"]{2,60})['\"]").matcher(desc);
        if (m.find()) return norm(m.group(1));
        String d = desc.toLowerCase(Locale.ROOT);
        d = d.split("\\s+(?:in|on|at|inside|within|from|near|under|above|below|of)\\s+(?:the|a|an|my|this)\\b", 2)[0];
        d = d.replaceAll("^(?:the|a|an)\\s+", "");
        d = d.replaceAll("(?:\\s+(?:button|icon|tab|menu|item|option|link|field|tile|card|template|thumbnail|entry|checkbox|label|box))+$", "");
        return norm(d);
    }

    static List<Cand> rank(Scan s, String desc, List<int[]> avoid) {
        List<Cand> out = new ArrayList<>();
        String q = core(desc);
        if (s == null || q.isEmpty()) return out;
        Set<String> qt = toks(q);
        String dl = desc.toLowerCase(Locale.ROOT);
        for (El e : s.els) {
            if (avoid != null) {
                boolean skip = false;
                for (int[] a : avoid) if (Math.hypot(e.cx() - a[0], e.cy() - a[1]) < 24) { skip = true; break; }
                if (skip) continue;
            }
            String n = norm(e.name);
            if (n.isEmpty()) continue;
            double sc = 0;
            if (n.equals(q)) sc = 1.0;
            else if (q.length() >= 3 && n.contains(q)) sc = 0.70 + 0.25 * q.length() / (double) n.length();
            else if (n.length() >= 3 && q.contains(n)) sc = 0.62 + 0.25 * n.length() / (double) q.length();
            else {
                Set<String> nt = toks(n);
                if (!qt.isEmpty() && !nt.isEmpty()) {
                    Set<String> in = new HashSet<>(qt); in.retainAll(nt);
                    double a = in.size() / (double) qt.size(), b = in.size() / (double) nt.size();
                    if (a >= 0.5) sc = 0.30 + 0.35 * a * b + 0.15 * a;
                }
            }
            if (sc <= 0) continue;
            if (INTERACTIVE.contains(e.type)) sc += 0.03;
            if (dl.contains("menu") && e.type.equals("MenuItem")) sc += 0.03;
            if (dl.contains("tab") && e.type.equals("TabItem")) sc += 0.03;
            if (dl.contains("button") && e.type.equals("Button")) sc += 0.03;
            Cand c = new Cand(); c.e = e; c.score = Math.min(1.0, sc);
            out.add(c);
        }
        out.sort((x, y) -> Double.compare(y.score, x.score));
        return out;
    }

    /** A candidate that is clearly the one (strong name match, no look-alike elsewhere). */
    static Cand confident(List<Cand> c) {
        if (c.isEmpty()) return null;
        Cand t = c.get(0);
        if (t.score < 0.85) return null;
        for (int i = 1; i < c.size(); i++) {
            Cand o = c.get(i);
            if (o.score < t.score - 0.06) break;
            if (Math.hypot(o.e.cx() - t.e.cx(), o.e.cy() - t.e.cy()) > 60) return null;
        }
        return t;
    }
}

/* =============================================================== */
/*  USER FACTS -- what Proton remembers about YOU (~/.proton/user.json) */
/* =============================================================== */

final class UserFacts {
    static final int MAX = 40;

    private static File file() { return new File(ProtonMemory.DIR, "user.json"); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load() {
        File f = file();
        Map<String, Object> m = f.isFile() ? ProtonMemory.readMap(f) : null;
        if (m == null) m = new LinkedHashMap<>();
        if (!(m.get("facts") instanceof List)) m.put("facts", new ArrayList<Object>());
        if (m.get("name") == null) m.put("name", "");
        return m;
    }

    private static void save(Map<String, Object> m) {
        try { ProtonMemory.ensureDir(); ProtonMemory.save(file(), m); } catch (Throwable ignored) {}
    }

    static synchronized String name() {
        if (!file().isFile()) return "";
        Object o = load().get("name");
        return o == null ? "" : o.toString().trim();
    }

    static synchronized void setName(String n) {
        Map<String, Object> m = load();
        m.put("name", n == null ? "" : n.trim());
        save(m);
    }

    @SuppressWarnings("unchecked")
    static synchronized List<String> facts() {
        List<String> out = new ArrayList<>();
        if (!file().isFile()) return out;
        for (Object o : (List<Object>) load().get("facts")) if (o != null) out.add(o.toString());
        return out;
    }

    @SuppressWarnings("unchecked")
    static synchronized void addFact(String f) {
        if (f == null || f.trim().isEmpty()) return;
        Map<String, Object> m = load();
        List<Object> l = (List<Object>) m.get("facts");
        String t = f.trim();
        for (Object o : l) if (o != null && o.toString().equalsIgnoreCase(t)) return;
        l.add(t);
        while (l.size() > MAX) l.remove(0);
        save(m);
    }

    /** "everything" wipes it all; otherwise removes facts that mention the phrase. Returns how many went. */
    @SuppressWarnings("unchecked")
    static synchronized int forget(String what) {
        if (!file().isFile()) return 0;
        Map<String, Object> m = load();
        List<Object> l = (List<Object>) m.get("facts");
        int before = l.size();
        String w = what == null ? "" : what.toLowerCase(Locale.ROOT).trim();
        if (w.matches("everything|all|it all|everything about me|all of it")) {
            l.clear();
            m.put("name", "");
            before += 1;
        } else {
            l.removeIf(o -> o != null && o.toString().toLowerCase(Locale.ROOT).contains(w));
        }
        save(m);
        return before - l.size();
    }

    static synchronized String promptBlock() {
        if (!file().isFile()) return "";
        String n = name();
        List<String> f = facts();
        if (n.isEmpty() && f.isEmpty()) return "";
        StringBuilder b = new StringBuilder("- USER PROFILE (told to you by the user; first person here means the user)");
        if (!n.isEmpty()) b.append(": name is ").append(n);
        b.append('\n');
        for (String x : f) b.append("  * ").append(x.length() > 200 ? x.substring(0, 200) : x).append('\n');
        return b.toString();
    }
}

/* =============================================================== */
/*  APPROVAL WINDOW -- red / black "ATTENTION" gate for risky skills */
/* =============================================================== */

final class ApprovalDialog {
    private static final Map<String, ApprovalDialog> OPEN = new HashMap<>();
    private JDialog dlg;
    private javax.swing.Timer pulse;

    /** Opens (or re-focuses) the approval window for one skill. Safe from any thread. */
    static void show(final String name, final String title, final String desc, final List<String> reasons, final String code,
                     final Runnable onApprove, final Runnable onDeny) {
        if (GraphicsEnvironment.isHeadless()) return;
        SwingUtilities.invokeLater(() -> {
            try {
                ApprovalDialog old = OPEN.get(name);
                if (old != null && old.dlg != null && old.dlg.isShowing()) { old.dlg.toFront(); return; }
                ApprovalDialog d = new ApprovalDialog();
                d.build(name, title, desc, reasons, code, onApprove, onDeny);
                OPEN.put(name, d);
            } catch (Throwable ignored) {}
        });
    }

    /** Closes the window (for example when the skill was approved by voice). */
    static void close(final String name) {
        SwingUtilities.invokeLater(() -> {
            ApprovalDialog d = OPEN.remove(name);
            if (d != null) d.dispose();
        });
    }

    private void dispose() {
        if (pulse != null) pulse.stop();
        if (dlg != null) dlg.dispose();
    }

    private void build(final String name, String title, String desc, List<String> reasons, String code,
                       final Runnable onApprove, final Runnable onDeny) {
        boolean translucent = false;
        try {
            translucent = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                .isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
        } catch (Throwable ignored) {}
        dlg = new JDialog((Frame) null);
        dlg.setUndecorated(true);
        dlg.setAlwaysOnTop(true);
        dlg.setModalityType(Dialog.ModalityType.MODELESS);
        if (translucent) { try { dlg.setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) { translucent = false; } }
        final Panel p = new Panel(title, desc, reasons, code, translucent);
        dlg.setContentPane(p);
        dlg.pack();
        Rectangle sb = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration().getBounds();
        dlg.setLocation(sb.x + (sb.width - dlg.getWidth()) / 2, sb.y + (sb.height - dlg.getHeight()) / 3);
        final boolean[] fired = {false};
        p.onApprove = () -> { if (fired[0]) return; fired[0] = true; OPEN.remove(name); dispose(); if (onApprove != null) onApprove.run(); };
        p.onDeny    = () -> { if (fired[0]) return; fired[0] = true; OPEN.remove(name); dispose(); if (onDeny != null) onDeny.run(); };
        p.onClose   = () -> { OPEN.remove(name); dispose(); };      // dismissed: the skill stays pending
        p.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("ESCAPE"), "close");
        p.getActionMap().put("close", new AbstractAction() { public void actionPerformed(java.awt.event.ActionEvent e) { p.onClose.run(); } });
        pulse = new javax.swing.Timer(40, e -> { p.phase += 0.09f; p.repaint(); });
        dlg.setVisible(true);
        pulse.start();
        try { Toolkit.getDefaultToolkit().beep(); } catch (Throwable ignored) {}
        dlg.toFront();
    }

    @SuppressWarnings("serial")
    static final class Panel extends JComponent {
        static final Color BLACK = new Color(0x0A0A0A), RED = new Color(0xFF1E2D), DEEP = new Color(0x7A0A12), TXT = new Color(0xF2F2F2), DIM = new Color(0x9A9A9A);
        final String title, desc;
        final List<String> reasons;
        final List<String> codeLines = new ArrayList<>();
        final boolean translucent;
        volatile float phase = 0f;
        Runnable onApprove, onDeny, onClose;
        private final Rectangle approveR = new Rectangle(), denyR = new Rectangle(), closeR = new Rectangle();
        private int hover = 0;                 // 1 approve, 2 deny, 3 close
        private int W = 468, H = 300;
        private Point drag;

        Panel(String title, String desc, List<String> reasons, String code, boolean translucent) {
            this.title = title == null ? "Skill" : title;
            this.desc = desc == null ? "" : desc;
            this.reasons = reasons == null || reasons.isEmpty() ? Arrays.asList("Change files or settings on your PC") : reasons;
            this.translucent = translucent;
            for (String ln : (code == null ? "" : code).replace("\r", "").split("\n")) {
                String t = ln.trim();
                if (t.isEmpty() || t.startsWith("[Console]::OutputEncoding") || t.startsWith("$ProgressPreference")) continue;
                codeLines.add(ln.length() > 62 ? ln.substring(0, 61) + "\u2026" : ln);
                if (codeLines.size() >= 7) break;
            }
            int n = Math.min(5, this.reasons.size());
            H = 218 + n * 22 + (codeLines.isEmpty() ? 0 : 36 + codeLines.size() * 15) + 58;
            setPreferredSize(new Dimension(W, H));
            setOpaque(false);
            setFocusable(true);
            MouseAdapter ma = new MouseAdapter() {
                @Override public void mouseMoved(MouseEvent e) {
                    int h = approveR.contains(e.getPoint()) ? 1 : denyR.contains(e.getPoint()) ? 2 : closeR.contains(e.getPoint()) ? 3 : 0;
                    if (h != hover) { hover = h; setCursor(Cursor.getPredefinedCursor(h == 0 ? Cursor.DEFAULT_CURSOR : Cursor.HAND_CURSOR)); repaint(); }
                }
                @Override public void mouseExited(MouseEvent e) { hover = 0; repaint(); }
                @Override public void mousePressed(MouseEvent e) {
                    Point pt = e.getPoint();
                    if (approveR.contains(pt)) { if (onApprove != null) onApprove.run(); }
                    else if (denyR.contains(pt)) { if (onDeny != null) onDeny.run(); }
                    else if (closeR.contains(pt)) { if (onClose != null) onClose.run(); }
                    else drag = e.getPoint();
                }
                @Override public void mouseReleased(MouseEvent e) { drag = null; }
                @Override public void mouseDragged(MouseEvent e) {
                    Window w = SwingUtilities.getWindowAncestor(Panel.this);
                    if (drag != null && w != null) {
                        Point o = w.getLocation();
                        w.setLocation(o.x + e.getX() - drag.x, o.y + e.getY() - drag.y);
                    }
                }
            };
            addMouseListener(ma);
            addMouseMotionListener(ma);
        }

        private static String fit(String t, FontMetrics fm, int maxW) {
            if (fm.stringWidth(t) <= maxW) return t;
            while (t.length() > 1 && fm.stringWidth(t + "\u2026") > maxW) t = t.substring(0, t.length() - 1);
            return t + "\u2026";
        }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            float pulse = 0.5f + 0.5f * (float) Math.sin(phase);
            if (!translucent) { g.setColor(BLACK); g.fillRect(0, 0, w, h); }
            RoundRectangle2D.Float shape = new RoundRectangle2D.Float(2, 2, w - 4, h - 4, 18, 18);
            g.setColor(BLACK);
            g.fill(shape);
            // red glow behind the border, breathing
            for (int i = 6; i >= 1; i--) {
                g.setColor(new Color(255, 30, 45, (int) ((12 + 22 * pulse) / i)));
                g.setStroke(new BasicStroke(i * 2.2f));
                g.draw(shape);
            }
            Shape oldClip = g.getClip();
            g.clip(shape);
            // hazard stripes
            g.setColor(new Color(0x140607));
            g.fillRect(0, 0, w, 12);
            g.setColor(RED);
            for (int x = -20; x < w + 20; x += 24) {
                Path2D.Float st = new Path2D.Float();
                st.moveTo(x, 12); st.lineTo(x + 12, 12); st.lineTo(x + 24, 0); st.lineTo(x + 12, 0); st.closePath();
                g.fill(st);
            }
            g.setClip(oldClip);
            g.setStroke(new BasicStroke(1.8f));
            g.setColor(new Color(255, 30, 45, (int) (170 + 85 * pulse)));
            g.draw(shape);

            // warning triangle
            int tx = 26, ty = 30;
            Path2D.Float tri = new Path2D.Float();
            tri.moveTo(tx + 24, ty); tri.lineTo(tx + 48, ty + 42); tri.lineTo(tx, ty + 42); tri.closePath();
            g.setColor(new Color(255, 30, 45, (int) (200 + 55 * pulse)));
            g.fill(tri);
            g.setColor(BLACK);
            g.setFont(Fnt.get(Font.BOLD, 28f));
            g.drawString("!", tx + 20, ty + 37);

            // headline
            g.setFont(Fnt.get(Font.BOLD, 28f));
            g.setColor(RED);
            g.drawString("ATTENTION", 92, 56);
            Font small = Fnt.get(Font.BOLD, 11f);
            Map<java.awt.font.TextAttribute, Object> at = new HashMap<>();
            at.put(java.awt.font.TextAttribute.TRACKING, 0.14);
            g.setFont(small.deriveFont(at));
            g.setColor(TXT);
            g.drawString("A NEW SKILL IS ASKING FOR PERMISSION", 93, 76);

            // close x
            closeR.setBounds(w - 40, 20, 24, 24);
            g.setColor(hover == 3 ? RED : DIM);
            g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.drawLine(w - 34, 26, w - 22, 38); g.drawLine(w - 22, 26, w - 34, 38);

            g.setColor(new Color(255, 30, 45, 90));
            g.setStroke(new BasicStroke(1f));
            g.drawLine(24, 100, w - 24, 100);

            // skill name + description
            int y = 130;
            g.setFont(Fnt.get(Font.BOLD, 18f));
            g.setColor(Color.WHITE);
            g.drawString(fit(title, g.getFontMetrics(), w - 48), 26, y);
            g.setFont(Fnt.get(Font.PLAIN, 12f));
            g.setColor(DIM);
            y += 20;
            g.drawString(fit(desc, g.getFontMetrics(), w - 48), 26, y);

            // what it can do
            y += 32;
            g.setFont(small.deriveFont(at));
            g.setColor(RED);
            g.drawString("THIS SKILL CAN", 26, y);
            g.setFont(Fnt.get(Font.PLAIN, 13.5f));
            int n = Math.min(5, reasons.size());
            for (int i = 0; i < n; i++) {
                y += 22;
                g.setColor(RED);
                g.fillRect(28, y - 9, 8, 8);
                g.setColor(TXT);
                g.drawString(fit(reasons.get(i), g.getFontMetrics(), w - 80), 46, y);
            }

            // script preview (risky lines in red)
            if (!codeLines.isEmpty()) {
                y += 20;
                g.setFont(small.deriveFont(at));
                g.setColor(DIM);
                g.drawString("SCRIPT PREVIEW", 26, y);
                int bh = codeLines.size() * 15 + 12;
                RoundRectangle2D.Float box = new RoundRectangle2D.Float(24, y + 8, w - 48, bh, 8, 8);
                g.setColor(new Color(0x141414));
                g.fill(box);
                g.setColor(new Color(0x3A1014));
                g.draw(box);
                g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
                int ly = y + 8 + 17;
                for (String ln : codeLines) {
                    boolean risky = SkillStore.CAUTION_RX.matcher(ln).find() || SkillStore.BLOCK_RX.matcher(ln).find();
                    g.setColor(risky ? new Color(0xFF5560) : new Color(0xB8B8B8));
                    g.drawString(fit(ln, g.getFontMetrics(), w - 70), 32, ly);
                    ly += 15;
                }
                y += 8 + bh;
            }

            // buttons
            int by = h - 66, bw = (w - 48 - 14) / 2, bh2 = 42;
            denyR.setBounds(24, by, bw, bh2);
            approveR.setBounds(24 + bw + 14, by, bw, bh2);
            RoundRectangle2D.Float dr = new RoundRectangle2D.Float(denyR.x, denyR.y, denyR.width, denyR.height, 10, 10);
            g.setColor(hover == 2 ? new Color(0x2A1013) : new Color(0x151515));
            g.fill(dr);
            g.setColor(hover == 2 ? RED : new Color(0x5A1A20));
            g.setStroke(new BasicStroke(1.6f));
            g.draw(dr);
            g.setFont(Fnt.get(Font.BOLD, 14f));
            g.setColor(TXT);
            FontMetrics fm = g.getFontMetrics();
            g.drawString("DENY", denyR.x + (denyR.width - fm.stringWidth("DENY")) / 2, denyR.y + 26);

            RoundRectangle2D.Float ar = new RoundRectangle2D.Float(approveR.x, approveR.y, approveR.width, approveR.height, 10, 10);
            g.setPaint(new GradientPaint(0, approveR.y, hover == 1 ? new Color(0xFF4150) : RED, 0, approveR.y + approveR.height, DEEP));
            g.fill(ar);
            g.setColor(new Color(255, 255, 255, hover == 1 ? 120 : 40));
            g.draw(ar);
            g.setColor(Color.WHITE);
            g.drawString("APPROVE", approveR.x + (approveR.width - fm.stringWidth("APPROVE")) / 2, approveR.y + 26);

            g.setFont(Fnt.get(Font.PLAIN, 10.5f));
            g.setColor(DIM);
            String hint = "Or say \u201Capprove\u201D. Only approve skills you trust.";
            g.drawString(hint, (w - g.getFontMetrics().stringWidth(hint)) / 2, h - 12);
            g.dispose();
        }
    }
}

/* =============================================================== */
/*  SKILLS -- abilities Proton writes for itself (~/.proton/skills) */
/* =============================================================== */

final class SkillStore {
    static File dir() { return new File(ProtonMemory.DIR, "skills"); }

    static String str(Object o) { return o == null ? "" : o.toString().trim(); }
    static boolean truthy(Object o) { return Boolean.TRUE.equals(o) || "true".equalsIgnoreCase(str(o)); }

    static String clean(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (n.length() > 40) n = n.substring(0, 40).replaceAll("_+$", "");
        return n;
    }

    static String ext(String lang) { return lang.equals("powershell") ? ".ps1" : lang.equals("python") ? ".py" : ".sh"; }
    static File specFile(String name) { return new File(dir(), name + ".json"); }
    static File scriptFile(Map<String, Object> spec) { return new File(dir(), clean(str(spec.get("name"))) + ext(str(spec.get("language")))); }

    static synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        File[] fs = dir().isDirectory() ? dir().listFiles((d, n) -> n.endsWith(".json")) : null;
        if (fs == null) return out;
        Arrays.sort(fs);
        for (File f : fs) { Map<String, Object> m = ProtonMemory.readMap(f); if (m != null && !str(m.get("name")).isEmpty()) out.add(m); }
        return out;
    }

    static synchronized Map<String, Object> get(String name) {
        File f = specFile(clean(name));
        return f.isFile() ? ProtonMemory.readMap(f) : null;
    }

    static synchronized void save(Map<String, Object> spec, String code) throws IOException {
        ProtonMemory.ensureDir();
        if (!dir().isDirectory()) dir().mkdirs();
        String lang = str(spec.get("language"));
        String body = code;
        if (lang.equals("powershell"))
            body = "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\n$ProgressPreference = 'SilentlyContinue'\n" + code;
        byte[] raw = body.replace("\r\n", "\n").replace("\n", lang.equals("powershell") ? "\r\n" : "\n").getBytes(StandardCharsets.UTF_8);
        if (lang.equals("powershell")) {      // BOM so Windows PowerShell 5.1 reads UTF-8 correctly
            byte[] b = new byte[raw.length + 3];
            b[0] = (byte) 0xEF; b[1] = (byte) 0xBB; b[2] = (byte) 0xBF;
            System.arraycopy(raw, 0, b, 3, raw.length);
            raw = b;
        }
        java.nio.file.Files.write(scriptFile(spec).toPath(), raw);
        ProtonMemory.save(specFile(clean(str(spec.get("name")))), spec);
    }

    static synchronized String code(Map<String, Object> spec) {
        try {
            String t = new String(java.nio.file.Files.readAllBytes(scriptFile(spec).toPath()), StandardCharsets.UTF_8);
            if (t.startsWith("\uFEFF")) t = t.substring(1);
            return t.replace("\r\n", "\n");
        } catch (Throwable e) { return ""; }
    }

    static synchronized boolean delete(String name) {
        Map<String, Object> sp = get(name);
        if (sp == null) return false;
        scriptFile(sp).delete();
        return specFile(clean(name)).delete();
    }

    @SuppressWarnings("unchecked")
    static synchronized void update(String name, java.util.function.Consumer<Map<String, Object>> fn) {
        Map<String, Object> sp = get(name);
        if (sp == null) return;
        fn.accept(sp);
        try { ProtonMemory.save(specFile(clean(name)), sp); } catch (Throwable ignored) {}
    }

    static void touch(String name) {
        update(name, m -> {
            m.put("runs", (long) ProtonMemory.n(m.get("runs"), 0) + 1);
            m.put("lastRun", ProtonMemory.now());
        });
    }

    /** Best skill for a spoken sentence (trigger phrases), or null. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> match(String text) {
        String n = UiaScanner.norm(text);
        if (n.isEmpty()) return null;
        Set<String> tt = UiaScanner.toks(n);
        Map<String, Object> best = null; double bs = 0;
        for (Map<String, Object> sp : list()) {
            Object to = sp.get("triggers");
            if (!(to instanceof List)) continue;
            for (Object t : (List<Object>) to) {
                String tn = UiaScanner.norm(str(t));
                if (tn.length() < 4) continue;
                double sc = 0;
                if (n.contains(tn)) sc = 1.0 + 0.1 * tn.length() / n.length();
                else {
                    Set<String> kt = UiaScanner.toks(tn);
                    if (kt.size() >= 2) {
                        Set<String> in = new HashSet<>(kt); in.retainAll(tt);
                        double cont = in.size() / (double) kt.size();
                        if (cont >= 0.8 && tt.size() <= kt.size() + 4) sc = 0.85 * cont;
                    }
                }
                if (sc > bs) { bs = sc; best = sp; }
            }
        }
        return bs >= 0.8 ? best : null;
    }

    /** Words in the sentence that name an installed skill. */
    static Map<String, Object> byWords(String text) {
        Set<String> tt = UiaScanner.toks(UiaScanner.norm(text));
        Map<String, Object> best = null; double bs = 0;
        for (Map<String, Object> sp : list()) {
            Set<String> st = UiaScanner.toks(UiaScanner.norm(str(sp.get("name")).replace('_', ' ') + " " + str(sp.get("title"))));
            st.remove("skill");
            if (st.isEmpty()) continue;
            Set<String> in = new HashSet<>(st); in.retainAll(tt);
            double sc = in.size() / (double) st.size();
            if (sc > bs) { bs = sc; best = sp; }
        }
        return bs >= 0.5 ? best : null;
    }

    static String promptLine() {
        List<Map<String, Object>> l = list();
        if (l.isEmpty()) return "";
        StringBuilder b = new StringBuilder("- INSTALLED SKILLS (emit action skill with the name to run one):\n");
        int n = 0;
        for (Map<String, Object> sp : l) {
            if (n++ >= 12) break;
            String d = str(sp.get("description"));
            if (d.length() > 90) d = d.substring(0, 90);
            b.append("  * ").append(str(sp.get("name"))).append(" = ").append(str(sp.get("title"))).append(": ").append(d).append('\n');
        }
        return b.toString();
    }

    /* ----------------------------- safety ----------------------------- */

    static final java.util.regex.Pattern BLOCK_RX = java.util.regex.Pattern.compile(
        "(?i)format-volume|\\bformat\\s+[a-z]:|diskpart|bcdedit|cipher\\s+/w|vssadmin\\s+delete|reg(?:\\.exe)?\\s+delete|rd\\s+/s|rmdir\\s+/s|\\bdel\\s+/[fsq]"
      + "|rm\\s+-rf\\s+[/~]|mkfs|dd\\s+if=|invoke-expression|\\biex\\b|downloadstring|-encodedcommand|\\s-enc\\s|frombase64string|certutil[^\\n]*-urlcache"
      + "|set-mppreference|disable-windowsdefender|add-mppreference|mimikatz|lsass|net\\s+user[^\\n]*/add|new-localuser|add-localgroupmember"
      + "|sc(?:\\.exe)?\\s+(?:create|delete)|new-service|remove-item[^\\n]*(?:system32|\\\\windows\\\\|program files)|netsh\\s+advfirewall[^\\n]*(?:off|disable)"
      + "|keylog|getasynckeystate|set-executionpolicy|start-process[^\\n]*-verb\\s+runas|eval\\(|exec\\(|base64\\.b64decode");
    static final java.util.regex.Pattern CAUTION_RX = java.util.regex.Pattern.compile(
        "(?i)remove-item|\\bdel\\b|\\berase\\b|set-content|add-content|out-file|new-item|move-item|copy-item|rename-item|set-itemproperty|new-itemproperty"
      + "|stop-process|\\bkill\\b|taskkill|stop-service|restart-service|start-service|start-process|invoke-webrequest|invoke-restmethod|\\bcurl\\b|\\bwget\\b"
      + "|\\bnet\\s+|netsh|schtasks|reg(?:\\.exe)?\\s+add|\\bsetx\\b|>>|stop-computer|restart-computer|shutdown|send-mailmessage|clear-recyclebin|set-service"
      + "|disable-|enable-|install-|uninstall-|os\\.remove|shutil\\.rmtree|subprocess|os\\.system|requests\\.|urllib|socket\\.|rm\\s+-");

    /** What a skill that needs approval is able to do, in plain words (for the approval window). */
    static List<String> riskReasons(String code) {
        List<String> out = new ArrayList<>();
        String[][] cats = {
            {"Create, change or delete files on your PC", "(?i)remove-item|\\bdel\\b|\\berase\\b|set-content|add-content|out-file|new-item|move-item|copy-item|rename-item|>>|os\\.remove|shutil\\.rmtree|rm\\s+-"},
            {"Start or stop programs and services", "(?i)stop-process|\\bkill\\b|taskkill|stop-service|restart-service|start-service|start-process|subprocess|os\\.system"},
            {"Connect to the internet", "(?i)invoke-webrequest|invoke-restmethod|\\bcurl\\b|\\bwget\\b|requests\\.|urllib|socket\\."},
            {"Change system or network settings", "(?i)set-itemproperty|new-itemproperty|reg(?:\\.exe)?\\s+add|\\bsetx\\b|netsh|\\bnet\\s+|schtasks|set-service|disable-|enable-|install-|uninstall-"},
            {"Shut down or restart your PC", "(?i)stop-computer|restart-computer|shutdown"},
            {"Send e-mail", "(?i)send-mailmessage"},
            {"Empty the recycle bin", "(?i)clear-recyclebin"}
        };
        for (String[] c : cats) if (java.util.regex.Pattern.compile(c[1]).matcher(code).find()) out.add(c[0]);
        if (out.isEmpty()) out.add("Change files or settings on your PC");
        return out;
    }

    /** {level, reason}: level is "safe", "caution" (needs the user's approval) or "block". */
    static String[] assess(String code) {
        java.util.regex.Matcher b = BLOCK_RX.matcher(code);
        if (b.find()) return new String[]{"block", b.group().trim()};
        java.util.regex.Matcher c = CAUTION_RX.matcher(code);
        if (c.find()) return new String[]{"caution", c.group().trim()};
        return new String[]{"safe", ""};
    }
}

/* =============================================================== */
/*  APP MEMORY -- ~/.proton/<app>.json + click screenshots         */
/* =============================================================== */

/**
 * Remembers every GUI Proton has learned, the way a person does: the first time an app is
 * operated Proton records what it clicked (where, in window-relative terms), keeps a marked
 * screenshot and a short description of the layout; next time it checks the remembered
 * spot first. Files live in  <user home>/.proton  (created only if it does not exist yet).
 */
final class ProtonMemory {
    static final File DIR = new File(System.getProperty("user.home"), ".proton");
    static final Object LOCK = new Object();
    static final int MAX_ELEMENTS = 80, MAX_SHOTS = 40;
    static final Set<String> seenThisRun = new HashSet<>();
    static final Set<String> recalledShown = new HashSet<>();

    static final class Fg { String proc = "", title = ""; Rectangle rect; }
    static final class Learned { boolean newApp, newElement, moved; }

    /** Creates ~/.proton only when it is missing. */
    static File ensureDir() {
        if (!DIR.isDirectory()) DIR.mkdirs();
        return DIR;
    }

    static String now() { return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()); }

    static String slug(String s, int max) {
        String t = (s == null ? "" : s).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (t.length() > max) t = t.substring(0, max).replaceAll("-+$", "");
        return t.isEmpty() ? "x" : t;
    }

    static double n(Object o, double d) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        try { return o == null ? d : Double.parseDouble(o.toString()); } catch (Exception e) { return d; }
    }
    static double r4(double v) { return Math.round(v * 10000.0) / 10000.0; }

    /* ------------------------- foreground window ------------------------- */

    static Fg foreground() {
        if (!Brain.isWin()) return null;
        try {
            String script = String.join("\n",
                "$ErrorActionPreference='SilentlyContinue'",
                "Add-Type @\"",
                "using System;",
                "using System.Text;",
                "using System.Runtime.InteropServices;",
                "public class PFG {",
                "  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }",
                "  [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow();",
                "  [DllImport(\"user32.dll\")] public static extern bool GetWindowRect(IntPtr h, out RECT r);",
                "  [DllImport(\"user32.dll\", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);",
                "  [DllImport(\"user32.dll\")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);",
                "}",
                "\"@",
                "$h = [PFG]::GetForegroundWindow()",
                "$r = New-Object PFG+RECT",
                "[void][PFG]::GetWindowRect($h, [ref]$r)",
                "$sb = New-Object System.Text.StringBuilder 512",
                "[void][PFG]::GetWindowText($h, $sb, 512)",
                "$procId = [uint32]0",
                "[void][PFG]::GetWindowThreadProcessId($h, [ref]$procId)",
                "$p = Get-Process -Id $procId",
                "Write-Output (\"PFG|\" + $p.ProcessName + \"|\" + $r.L + \"|\" + $r.T + \"|\" + $r.R + \"|\" + $r.B + \"|\" + $sb.ToString())");
            ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", "-");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (OutputStream os = p.getOutputStream()) { os.write(script.getBytes(StandardCharsets.UTF_8)); }
            if (!p.waitFor(6, TimeUnit.SECONDS)) { p.destroyForcibly(); return null; }
            String out = Brain.readStr(p.getInputStream());
            for (String line : out.split("\\r?\\n")) {
                if (!line.startsWith("PFG|")) continue;
                String[] a = line.split("\\|", 7);
                if (a.length < 6) continue;
                Fg f = new Fg();
                f.proc = a[1].trim();
                f.title = a.length >= 7 ? a[6].trim() : "";
                int l = Integer.parseInt(a[2].trim()), t = Integer.parseInt(a[3].trim());
                int r = Integer.parseInt(a[4].trim()), b = Integer.parseInt(a[5].trim());
                if (r - l >= 120 && b - t >= 40) {
                    Rectangle rc = new Rectangle(l, t, r - l, b - t);
                    Rectangle vb = new Rectangle(0, 0, 0, 0);
                    for (GraphicsDevice gd : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices())
                        vb = vb.union(gd.getDefaultConfiguration().getBounds());
                    if (rc.width <= vb.width * 1.25 && rc.height <= vb.height * 1.25) f.rect = rc;
                }
                return f;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Stable app identity from the foreground window (process name; title for generic hosts). */
    static String keyFor(String proc, String title) {
        String p = proc == null ? "" : proc.toLowerCase(Locale.ROOT).trim();
        String t = title == null ? "" : title.trim();
        if (p.equals("explorer") && t.equals("Program Manager")) return "desktop";
        if (p.isEmpty() || p.equals("java") || p.equals("javaw") || p.equals("applicationframehost")) {
            String first = t.split("\\s[-\\u2013\\u2014]\\s|:")[0].trim();
            return first.isEmpty() ? "" : slug(first, 40);
        }
        return slug(p, 40);
    }

    /* ------------------------------ json io ------------------------------ */

    @SuppressWarnings("unchecked")
    static Map<String, Object> readMap(File f) {
        try {
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            Object o = Brain.jparse(s);
            return (o instanceof Map) ? (Map<String, Object>) o : null;
        } catch (Throwable t) { return null; }
    }

    static void save(File f, Map<String, Object> m) throws IOException {
        StringBuilder b = new StringBuilder();
        w(b, m, 0);
        b.append('\n');
        File tmp = new File(f.getPath() + ".tmp");
        java.nio.file.Files.write(tmp.toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
        java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    static void pad(StringBuilder b, int n) { for (int i = 0; i < n; i++) b.append("  "); }

    static void w(StringBuilder b, Object o, int ind) {
        if (o == null) { b.append("null"); return; }
        if (o instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) o;
            if (m.isEmpty()) { b.append("{}"); return; }
            b.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                pad(b, ind + 1);
                b.append(Brain.js(String.valueOf(e.getKey()))).append(": ");
                w(b, e.getValue(), ind + 1);
                b.append(++i < m.size() ? ",\n" : "\n");
            }
            pad(b, ind); b.append('}');
        } else if (o instanceof List) {
            List<?> l = (List<?>) o;
            if (l.isEmpty()) { b.append("[]"); return; }
            b.append("[\n");
            for (int i = 0; i < l.size(); i++) {
                pad(b, ind + 1);
                w(b, l.get(i), ind + 1);
                b.append(i + 1 < l.size() ? ",\n" : "\n");
            }
            pad(b, ind); b.append(']');
        } else if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 1e15) b.append((long) d);
            else b.append(String.format(Locale.ROOT, "%.4f", d));
        } else if (o instanceof Boolean) {
            b.append(o.toString());
        } else {
            b.append(Brain.js(o.toString()));
        }
    }

    /* ----------------------------- matching ------------------------------ */

    static final Set<String> STOP = new HashSet<>(Arrays.asList(
        "the", "a", "an", "of", "in", "on", "to", "at", "and", "or", "is", "that", "this", "with", "for", "it", "its"));

    static Set<String> tokens(String d) {
        Set<String> out = new HashSet<>();
        for (String t : (d == null ? "" : d).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ").split("\\s+"))
            if (t.length() >= 2 && !STOP.contains(t)) out.add(t);
        return out;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> matchElem(List<Object> els, String desc) {
        if (els == null) return null;
        Set<String> a = tokens(desc);
        if (a.isEmpty()) return null;
        Map<String, Object> best = null; double bs = 0;
        for (Object o : els) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> e = (Map<String, Object>) o;
            Set<String> b = tokens(String.valueOf(e.get("desc")));
            if (b.isEmpty()) continue;
            Set<String> inter = new HashSet<>(a); inter.retainAll(b);
            Set<String> uni = new HashSet<>(a); uni.addAll(b);
            double sc = inter.size() / (double) uni.size();
            if (sc > bs) { bs = sc; best = e; }
        }
        return bs >= 0.6 ? best : null;
    }

    /** Remembered element for this app, or null. Never creates the folder. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> recall(String key, String desc) {
        File f = new File(DIR, key + ".json");
        if (!f.isFile()) return null;
        synchronized (LOCK) {
            Map<String, Object> m = readMap(f);
            if (m == null) return null;
            return matchElem((List<Object>) m.get("elements"), desc);
        }
    }

    static int recallScroll(String key, String desc) {
        Map<String, Object> e = recall(key, desc);
        return e == null ? 0 : (int) Math.round(n(e.get("scrollNotches"), 0));
    }

    static int[] expected(Map<String, Object> e, Rectangle win) {
        if (e == null || win == null) return null;
        double rx = n(e.get("relX"), -1), ry = n(e.get("relY"), -1);
        if (rx < 0 || ry < 0 || rx > 1.2 || ry > 1.2) return null;
        return new int[]{(int) Math.round(win.x + rx * win.width), (int) Math.round(win.y + ry * win.height)};
    }

    /** What Proton already knows about this app (layout + notes), for the vision prompt. */
    @SuppressWarnings("unchecked")
    static String hint(String key) {
        if (key == null) return null;
        File f = new File(DIR, key + ".json");
        if (!f.isFile()) return null;
        synchronized (LOCK) {
            Map<String, Object> m = readMap(f);
            if (m == null) return null;
            StringBuilder b = new StringBuilder();
            String lay = String.valueOf(m.get("layout") == null ? "" : m.get("layout")).trim();
            if (!lay.isEmpty()) b.append("Layout of this app: ").append(lay.length() > 450 ? lay.substring(0, 450) : lay).append(' ');
            Object no = m.get("notes");
            if (no instanceof List) {
                List<Object> l = (List<Object>) no;
                for (int i = Math.max(0, l.size() - 3); i < l.size(); i++) b.append("Note: ").append(l.get(i)).append(' ');
            }
            String r = b.toString().trim();
            return r.isEmpty() ? null : "Known from earlier use of this app: " + r;
        }
    }

    static boolean firstRecallThisRun(String key) {
        synchronized (LOCK) { return recalledShown.add(key); }
    }

    /* ------------------------------ updates ------------------------------ */

    static void setField(String key, String name, Object val) {
        File f = new File(DIR, key + ".json");
        if (!f.isFile()) return;
        synchronized (LOCK) {
            Map<String, Object> m = readMap(f);
            if (m == null) return;
            m.put(name, val);
            try { save(f, m); } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("unchecked")
    static void addNote(String key, String text) {
        if (key == null || text == null || text.isEmpty()) return;
        File f = new File(DIR, key + ".json");
        if (!f.isFile()) return;
        synchronized (LOCK) {
            Map<String, Object> m = readMap(f);
            if (m == null) return;
            List<Object> l = (List<Object>) m.get("notes");
            if (l == null) { l = new ArrayList<>(); m.put("notes", l); }
            if (l.contains(text)) return;
            l.add(text);
            while (l.size() > 30) l.remove(0);
            try { save(f, m); } catch (Throwable ignored) {}
        }
    }

    /** Stores one operated GUI element (and its marked screenshot) in <key>.json. */
    @SuppressWarnings("unchecked")
    static Learned record(String key, String display, String title, String action, String desc,
                          Rectangle win, int sx, int sy, boolean recalled, int scrollNet, BufferedImage marked) {
        synchronized (LOCK) {
            ensureDir();
            Learned L = new Learned();
            File f = new File(DIR, key + ".json");
            Map<String, Object> m = f.isFile() ? readMap(f) : null;
            if (m == null) {
                if (f.isFile()) {
                    try { java.nio.file.Files.move(f.toPath(), new File(DIR, key + ".json.bad").toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING); } catch (Throwable ignored) {}
                }
                m = new LinkedHashMap<>();
                m.put("app", key);
                m.put("displayName", display);
                m.put("firstSeen", now());
                m.put("lastUsed", now());
                m.put("visits", 0L);
                m.put("windowTitles", new ArrayList<Object>());
                m.put("layout", "");
                m.put("notes", new ArrayList<Object>());
                m.put("elements", new ArrayList<Object>());
                L.newApp = true;
            }
            m.put("displayName", display);
            if (seenThisRun.add(key)) m.put("visits", (long) n(m.get("visits"), 0) + 1);
            m.put("lastUsed", now());

            List<Object> titles = (List<Object>) m.get("windowTitles");
            if (titles == null) { titles = new ArrayList<>(); m.put("windowTitles", titles); }
            if (title != null && !title.isEmpty() && !titles.contains(title) && titles.size() < 8) titles.add(title);

            List<Object> els = (List<Object>) m.get("elements");
            if (els == null) { els = new ArrayList<>(); m.put("elements", els); }

            double rx = (sx - win.x) / (double) Math.max(1, win.width);
            double ry = (sy - win.y) / (double) Math.max(1, win.height);
            String shot = saveShot(key, desc, marked);
            Map<String, Object> el = matchElem(els, desc);
            if (el == null) {
                el = new LinkedHashMap<>();
                el.put("desc", desc);
                el.put("action", action);
                el.put("relX", r4(rx));
                el.put("relY", r4(ry));
                el.put("winW", (long) win.width);
                el.put("winH", (long) win.height);
                el.put("scrollNotches", (long) scrollNet);
                el.put("uses", 1L);
                el.put("recalls", recalled ? 1L : 0L);
                el.put("firstSeen", now());
                el.put("lastUsed", now());
                el.put("shot", shot);
                els.add(el);
                L.newElement = true;
                while (els.size() > MAX_ELEMENTS) {
                    int worst = 0; double wu = Double.MAX_VALUE;
                    for (int i = 0; i < els.size() - 1; i++) {
                        double u = n(((Map<String, Object>) els.get(i)).get("uses"), 1);
                        if (u < wu) { wu = u; worst = i; }
                    }
                    els.remove(worst);
                }
            } else {
                double dx = Math.abs(rx - n(el.get("relX"), rx)) * win.width;
                double dy = Math.abs(ry - n(el.get("relY"), ry)) * win.height;
                if (dx > 40 || dy > 40) L.moved = true;
                el.put("action", action);
                el.put("relX", r4(rx));
                el.put("relY", r4(ry));
                el.put("winW", (long) win.width);
                el.put("winH", (long) win.height);
                el.put("scrollNotches", (long) scrollNet);
                el.put("uses", (long) n(el.get("uses"), 0) + 1);
                if (recalled) el.put("recalls", (long) n(el.get("recalls"), 0) + 1);
                el.put("lastUsed", now());
                if (!shot.isEmpty()) el.put("shot", shot);
            }
            try { save(f, m); } catch (Throwable t) { return null; }
            return L;
        }
    }

    /* ----------------------------- screenshots ---------------------------- */

    static BufferedImage fit(BufferedImage src, int maxW) {
        int w = src.getWidth(), h = src.getHeight();
        int nw = Math.min(w, maxW);
        int nh = Math.max(1, (int) Math.round(h * (nw / (double) w)));
        BufferedImage out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(src, 0, 0, nw, nh, null);
        g.dispose();
        return out;
    }

    /** Copy of the screenshot with a ring + crosshair + label on the spot Proton operated. */
    static BufferedImage annotate(BufferedImage src, int x, int y, String label) {
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(src, 0, 0, null);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setStroke(new BasicStroke(6f));
        g.setColor(new Color(0, 0, 0, 170));
        g.drawOval(x - 24, y - 24, 48, 48);
        g.setStroke(new BasicStroke(3f));
        g.setColor(Theme.PAL_A[4]);
        g.drawOval(x - 24, y - 24, 48, 48);
        g.drawLine(x - 36, y, x - 14, y); g.drawLine(x + 14, y, x + 36, y);
        g.drawLine(x, y - 36, x, y - 14); g.drawLine(x, y + 14, x, y + 36);
        String t = label == null ? "" : label.trim();
        if (t.length() > 70) t = t.substring(0, 69) + "\u2026";
        Font f = Fnt.get(Font.BOLD, 15f);
        g.setFont(f);
        FontMetrics fm = g.getFontMetrics();
        int tw = fm.stringWidth(t) + 20, th = fm.getHeight() + 8;
        int bx = Math.max(6, Math.min(src.getWidth() - tw - 6, x + 30));
        int by = Math.max(6, Math.min(src.getHeight() - th - 6, y - 34 - th));
        g.setColor(new Color(8, 8, 20, 215));
        g.fillRoundRect(bx, by, tw, th, 12, 12);
        g.setColor(Theme.PAL_A[4]);
        g.drawRoundRect(bx, by, tw, th, 12, 12);
        g.setColor(Color.WHITE);
        g.drawString(t, bx + 10, by + 4 + fm.getAscent());
        g.dispose();
        return out;
    }

    static String saveShot(String key, String desc, BufferedImage img) {
        if (img == null) return "";
        try {
            File d = new File(new File(DIR, "shots"), key);
            if (!d.isDirectory()) d.mkdirs();
            String name = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date())
                        + "-" + slug(desc, 28) + ".jpg";
            File f = new File(d, name);
            ImageIO.write(fit(img, 1400), "jpg", f);
            File[] all = d.listFiles((dir, nm) -> nm.endsWith(".jpg"));
            if (all != null && all.length > MAX_SHOTS) {
                Arrays.sort(all, Comparator.comparingLong(File::lastModified));
                for (int i = 0; i < all.length - MAX_SHOTS; i++) all[i].delete();
            }
            return "shots/" + key + "/" + name;
        } catch (Throwable t) { return ""; }
    }
}

/* =============================================================== */
/*  MEMORY TOAST -- "memory updated" pop-up, stays a few seconds   */
/* =============================================================== */

final class MemoryToast {
    static final int HOLD_MS = 3400, FADE_MS = 380;
    private static JWindow win;
    private static ToastPanel panel;
    private static javax.swing.Timer tick;
    private static long shownAt;
    private static volatile boolean visible = false;
    private static boolean suspended = false;
    private static long suspendedAt = 0L;
    private static boolean translucent = false;

    /** kind 0 = learned / updated, kind 1 = recalled from memory. Safe from any thread. */
    static void show(final String head, final String sub, final int kind) {
        if (GraphicsEnvironment.isHeadless()) return;
        SwingUtilities.invokeLater(() -> {
            try {
                if (win == null) {
                    win = new JWindow();
                    win.setAlwaysOnTop(true);
                    win.setFocusableWindowState(false);
                    try { win.setAutoRequestFocus(false); } catch (Throwable ignored) {}
                    try {
                        translucent = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                            .isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
                        if (translucent) win.setBackground(new Color(0, 0, 0, 0));
                    } catch (Throwable ignored) { translucent = false; }
                    panel = new ToastPanel();
                    win.setContentPane(panel);
                }
                panel.set(head, sub, kind, translucent);
                Dimension d = panel.getPreferredSize();
                win.setSize(d);
                Rectangle sb = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
                win.setLocation(sb.x + (sb.width - d.width) / 2, sb.y + 26);
                try { win.setOpacity(1f); } catch (Throwable ignored) {}
                shownAt = System.currentTimeMillis();
                suspended = false;
                visible = true;
                if (!win.isVisible()) win.setVisible(true);
                panel.repaint();
                if (tick == null) tick = new javax.swing.Timer(30, e -> step());
                if (!tick.isRunning()) tick.start();
            } catch (Throwable ignored) {}
        });
    }

    private static void step() {
        if (suspended) return;
        long el = System.currentTimeMillis() - shownAt;
        if (el >= HOLD_MS + FADE_MS) { hideImmediate(); return; }
        float a = el <= HOLD_MS ? 1f : 1f - (float) (el - HOLD_MS) / FADE_MS;
        try { if (win != null) win.setOpacity(Math.max(0.05f, Math.min(1f, a))); } catch (Throwable ignored) {}
        if (panel != null) {
            panel.progress = el >= HOLD_MS ? 0f : 1f - (float) el / HOLD_MS;
            panel.repaint();
        }
    }

    private static void hideImmediate() {
        if (tick != null) tick.stop();
        if (win != null) win.setVisible(false);
        visible = false;
        suspended = false;
    }

    /** Hides the toast just while a screenshot is taken so it never ends up in what vision sees. */
    static boolean suspend() {
        if (!visible) return false;
        try {
            Runnable r = () -> {
                if (win != null && win.isVisible()) {
                    win.setVisible(false);
                    suspended = true;
                    suspendedAt = System.currentTimeMillis();
                }
            };
            if (SwingUtilities.isEventDispatchThread()) r.run(); else SwingUtilities.invokeAndWait(r);
            if (suspended) { Thread.sleep(110); return true; }
        } catch (Throwable ignored) {}
        return false;
    }

    static void resume() {
        SwingUtilities.invokeLater(() -> {
            if (suspended && win != null) {
                shownAt += System.currentTimeMillis() - suspendedAt;
                suspended = false;
                win.setVisible(true);
            }
        });
    }

    @SuppressWarnings("serial")
    static final class ToastPanel extends JComponent {
        String head = "", sub = "";
        int kind = 0;
        boolean translucent = false;
        volatile float progress = 1f;

        ToastPanel() { setOpaque(false); }

        void set(String h, String s, int k, boolean tr) {
            head = h == null ? "" : h; sub = s == null ? "" : s; kind = k; translucent = tr;
            progress = 1f;
        }

        private static String fit(String t, FontMetrics fm, int maxW) {
            if (fm.stringWidth(t) <= maxW) return t;
            while (t.length() > 1 && fm.stringWidth(t + "\u2026") > maxW) t = t.substring(0, t.length() - 1);
            return t + "\u2026";
        }

        @Override public Dimension getPreferredSize() {
            FontMetrics hf = getFontMetrics(Fnt.get(Font.BOLD, 14f));
            FontMetrics sf = getFontMetrics(Fnt.get(Font.PLAIN, 12f));
            int w = Math.max(hf.stringWidth(head), Math.min(380, sf.stringWidth(sub)));
            return new Dimension(Math.max(250, 62 + w + 26), 62);
        }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            Color c1 = kind == 2 ? new Color(0x22D3EE) : kind == 1 ? new Color(0x34D399) : Theme.PAL_A[2];
            Color c2 = kind == 2 ? new Color(0x2B6BFF) : kind == 1 ? Theme.PAL_B[0] : Theme.PAL_A[4];
            if (!translucent) { g.setColor(Theme.BG); g.fillRect(0, 0, w, h); }
            RoundRectangle2D.Float shape = new RoundRectangle2D.Float(1, 1, w - 2, h - 2, 22, 22);
            g.setPaint(new GradientPaint(0, 0, new Color(12, 11, 26, 244), 0, h, new Color(23, 20, 51, 244)));
            g.fill(shape);
            g.setPaint(new GradientPaint(0, 0, Theme.alpha(c1, 0.22), w, 0, Theme.alpha(c2, 0.05)));
            g.fill(shape);
            g.setStroke(new BasicStroke(1.4f));
            g.setPaint(new GradientPaint(0, 0, Theme.alpha(c1, 0.95), w, h, Theme.alpha(c2, 0.95)));
            g.draw(shape);

            // memory orb with three linked nodes
            int ox = 16, oy = (h - 32) / 2;
            g.setPaint(new GradientPaint(ox, oy, c1, ox + 32, oy + 32, c2));
            g.fillOval(ox, oy, 32, 32);
            g.setColor(new Color(255, 255, 255, 235));
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            if (kind == 2) {   // lightning bolt = a new skill
                g.fillPolygon(new int[]{ox + 18, ox + 9, ox + 15, ox + 13, ox + 23, ox + 17},
                              new int[]{oy + 6, oy + 18, oy + 18, oy + 27, oy + 14, oy + 14}, 6);
            } else {
                int ax = ox + 9, ay = oy + 20, bx = ox + 16, by = oy + 9, cx = ox + 23, cy = oy + 20;
                g.drawLine(ax, ay, bx, by); g.drawLine(bx, by, cx, cy); g.drawLine(ax, ay, cx, cy);
                g.fillOval(ax - 3, ay - 3, 6, 6); g.fillOval(bx - 3, by - 3, 6, 6); g.fillOval(cx - 3, cy - 3, 6, 6);
            }

            int tx = 62, maxW = w - tx - 18;
            g.setFont(Fnt.get(Font.BOLD, 14f));
            g.setColor(Theme.TEXT);
            g.drawString(fit(head, g.getFontMetrics(), maxW), tx, 27);
            g.setFont(Fnt.get(Font.PLAIN, 12f));
            g.setColor(Theme.TEXT2);
            g.drawString(fit(sub, g.getFontMetrics(), maxW), tx, 45);

            // time-left line
            g.setColor(Theme.alpha(c2, 0.18));
            g.fillRoundRect(tx, h - 9, maxW, 2, 2, 2);
            g.setColor(Theme.alpha(c2, 0.9));
            g.fillRoundRect(tx, h - 9, Math.max(0, (int) (maxW * progress)), 2, 2, 2);
            g.dispose();
        }
    }
}

/* =============================================================== */
/*  BRAIN -- chat + STT + TTS + actions + vision + memory          */
/* =============================================================== */

class Brain {

    static final String GOOGLE_BASE     = "https://generativelanguage.googleapis.com/v1beta";
    static final String GEMINI_PRO      = "gemini-3.8-flash";
    static final String GEMINI_FAST     = "gemini-3.5-flash-lite";
    static final String GEMINI_STT      = "gemini-3.5-transcribe";
    static final String GEMINI_TTS      = "gemini-3.8-flash-lite-tts";

    static final String OPENROUTER_BASE = "https://openrouter.ai/api/v1";
    static final String OR_MODEL        = "nvidia/nemotron-3.5-super-vl:free";
    static final String OR_TTS_MODEL    = "fish-audio/s2.1-pro-free:free";
    static final String DEFAULT_OPENROUTER_VOICE = "536d3a5e000945adb7038665781a4aca";
    static final String DEFAULT_GEMINI_VOICE     = "Puck";
    static final String OR_REFERER      = "https://tryprotonai.pages.dev";
    static final String OR_TITLE        = "PROTON AI";

    static String openrouterVoice() {
        String v = Prefs.getString("openrouterVoice", "").trim();
        return v.isEmpty() ? DEFAULT_OPENROUTER_VOICE : v;
    }

    static final class Target {
        final boolean google;
        final String model;
        Target(boolean google, String model) { this.google = google; this.model = model; }
        @Override public String toString() { return (google ? "google:" : "openrouter:") + model; }
    }

    static final class ApiException extends Exception {
        private static final long serialVersionUID = 1L;
        final String provider;
        final int status;
        ApiException(String provider, int status, String body) {
            super(provider + " " + status + ": " + shortStr(body));
            this.provider = provider;
            this.status = status;
        }
        boolean isRetryable() { return status == 429 || status == 502 || status == 503; }
    }

    static class ChatMsg { final String role, content; ChatMsg(String r, String c) { role = r; content = c; } }
    static class Step { String action = ""; String target = ""; long waitMs = 0; }
    static class Plan { String speech = ""; List<Step> steps = new ArrayList<>(); }

    final String googleKey;
    final String openrouterKey;
    final List<ChatMsg> history = new ArrayList<>();
    static final int HISTORY_MAX = 20;
    final Object planLock = new Object();

    volatile String sLastApp = "", sLastWindow = "", sLastTyped = "", sLastTopic = "";

    // Phase 2 Module C: fast foreground-window resolver with 500ms TTL.
    private static volatile String fgCacheTitle = "";
    private static volatile long fgCacheTime = 0L;
    private static final long FG_TTL_MS = 500L;

    /** Fast active-window title resolver (Windows User32 via PowerShell). Cached 500ms. */
    static String getForegroundTitle() {
        long now = System.currentTimeMillis();
        if (now - fgCacheTime < FG_TTL_MS) return fgCacheTitle;
        String title = "";
        if (isWin()) {
            try {
                String script =
                    "$ErrorActionPreference='SilentlyContinue'\n" +
                    "Add-Type @\"\n" +
                    "using System;\nusing System.Runtime.InteropServices;\n" +
                    "public class FGWin { [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow(); }\n" +
                    "\"@\n" +
                    "$hwnd = [FGWin]::GetForegroundWindow()\n" +
                    "$p = Get-Process | Where-Object { $_.MainWindowHandle -eq $hwnd } | Select-Object -First 1\n" +
                    "if ($p) { $p.MainWindowTitle }";
                ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile",
                        "-ExecutionPolicy", "Bypass", "-Command", "-");
                pb.redirectErrorStream(true);
                Process p = pb.start();
                try (OutputStream os = p.getOutputStream()) {
                    os.write(script.getBytes(StandardCharsets.UTF_8));
                }
                boolean done = p.waitFor(2, TimeUnit.SECONDS);
                String out = "";
                if (done) {
                    try (InputStream in = p.getInputStream()) {
                        out = readStr(in);
                    }
                } else {
                    p.destroyForcibly();
                }
                if (out != null) title = out.trim();
            } catch (Throwable ignored) {
                title = "";
            }
        }
        fgCacheTitle = title == null ? "" : title;
        fgCacheTime = System.currentTimeMillis();
        return fgCacheTitle;
    }

    // speech playback control (barge-in) & TTS circuit breakers
    static final byte[] TTS_EOF = new byte[0];
    volatile boolean speechCancelled = false;
    volatile long openrouterTtsBlockedUntil = 0L;
    volatile long geminiTtsBlockedUntil = 0L;
    volatile Clip activeClip;
    volatile SourceDataLine activeLine;
    volatile Process speechProc;
    final WarmWinTts warmWinTts = new WarmWinTts();
    final List<TtsStream> activeTtsStreams = java.util.Collections.synchronizedList(new ArrayList<>());

    static final class TtsStream {
        final java.util.concurrent.BlockingQueue<byte[]> queue = new java.util.concurrent.LinkedBlockingQueue<>();
        volatile AudioFormat format = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, 24000f, 16, 1, 2, 24000f, false);
        volatile Throwable error;
        volatile boolean ready = false;
        volatile boolean closed = false;
        volatile boolean hasAudio = false;
        volatile HttpURLConnection conn;
        final Object readyLock = new Object();

        void signalReady() {
            ready = true;
            synchronized (readyLock) { readyLock.notifyAll(); }
        }

        void abort() {
            closed = true;
            queue.clear();
            queue.offer(TTS_EOF);
            HttpURLConnection c = conn;
            if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} }
            signalReady();
        }
    }

    /* ---- Corner Mini-Orb Companion HUD hooks (wired by ProtonFrame) ---- */
    interface CompanionHooks {
        boolean shouldAccompany(int stepCount);
        void enter(int totalSteps);
        void onStep(int index, int total, String action, String target);
        void onDone();
        void exit(boolean completed);
        boolean isAborted();
    }
    static class CompanionAbort extends Exception {
        private static final long serialVersionUID = 1L;
        CompanionAbort() { super("aborted"); }
    }
    volatile CompanionHooks companion;

    /* ---- PROTON's own standalone mini-IDE ---- */
    volatile ProtonIDE codeIde;
    volatile java.util.function.Consumer<Boolean> debugThinking;
    volatile String ideFile = "";
    volatile String ideLang = "";
    volatile String ideCode = "";
    volatile boolean ideActive = false;

    void disposeIde() {
        ProtonIDE w = codeIde;
        codeIde = null;
        if (w != null) {
            try { w.disposeWindow(); } catch (Throwable ignored) {}
        }
    }

    // Dock timing: keep the mini-orb docked long enough for the target app to finish.
    static final long MIN_DOCK_MS    = 5000;  // minimum time docked for an LLM action plan
    static final long DONE_LINGER_MS = 1800;  // extra hold after the last step finishes
    volatile boolean dockActive   = false;    // companion currently docked (either path)
    volatile boolean reflexDocked = false;    // docked on demand by a reflex action
    volatile long    reflexLinger = 0L;       // how long to stay docked after a reflex action
    volatile boolean skipLinger   = false;    // vision path: expand right away once the answer is ready
    volatile String  lastScreenDesc = "";     // last thing the vision model saw (for follow-ups)
    volatile long    lastScreenTime = 0L;

    private static boolean needsDock(String a) {
        switch (a) {
            case "openapp": case "openurl": case "search": case "youtube": case "type":
            case "press": case "hotkey": case "closeapp": case "focus": case "click":
            case "doubleclick": case "rightclick": case "scroll": case "findclick":
            case "findmove": case "move": case "moverel":
            case "finddoubleclick": case "bluej": case "gui":
                return true;
            default: return false;
        }
    }

    /** Dock to the corner orb before ANY desktop-touching action (even a tiny type),
     *  so keyboard focus stays with the app being driven. */
    private void ensureDocked(String action, String target) {
        CompanionHooks h = companion;
        if (h == null || dockActive) return;
        dockActive = true;
        reflexDocked = true;
        try {
            h.enter(1);
            try { h.onStep(0, 1, action, target); } catch (Throwable ignored) {}
            Thread.sleep(320); // let the glide settle so focus is released to the target app
        } catch (Throwable ignored) {}
        long linger;
        switch (action == null ? "" : action) {
            case "openurl": case "search": case "youtube": linger = 4500; break;
            case "openapp": linger = 3000; break;
            case "type": linger = 1800; break;
            case "closeapp": linger = 1200; break;
            default: linger = 1500;
        }
        if (linger > reflexLinger) reflexLinger = linger;
    }

    /** Holds the dock after a reflex action, then glides back to the full window. */
    private void finishReflexDock() {
        if (!reflexDocked) return;
        CompanionHooks h = companion;
        boolean aborted = false;
        try {
            if (h != null) { try { h.onDone(); } catch (Throwable ignored) {} }
            sleepAbortable(skipLinger ? 250 : Math.max(reflexLinger, DONE_LINGER_MS));
        } catch (CompanionAbort a) {
            aborted = true;
        } finally {
            skipLinger = false;
            reflexDocked = false;
            dockActive = false;
            reflexLinger = 0L;
            try { if (h != null) h.exit(!aborted); } catch (Throwable ignored) {}
            try { Thread.sleep(320); } catch (InterruptedException ignored) {}
        }
    }

    /** Abort-aware sleep: waits in slices so a mini-orb click aborts promptly. */
    private void sleepAbortable(long ms) throws CompanionAbort {
        if (ms <= 0) return;
        long deadline = System.currentTimeMillis() + Math.min(ms, 60000);
        long remaining = Math.min(ms, 60000);
        while (remaining > 0) {
            CompanionHooks h = companion;
            if (h != null && h.isAborted()) throw new CompanionAbort();
            long slice = Math.min(100, remaining);
            try { Thread.sleep(slice); } catch (InterruptedException ie) { throw new CompanionAbort(); }
            remaining = deadline - System.currentTimeMillis();
        }
    }

    Brain(String gk, String ork) {
        this.googleKey = main.cleanKey(gk);
        this.openrouterKey = main.cleanKey(ork);
        warmUp(); startSkillRuntime();
    }
    boolean hasGoogle() { return !googleKey.isEmpty(); }
    boolean hasOpenRouter() { return !openrouterKey.isEmpty(); }
    boolean hasKey() { return hasGoogle() || hasOpenRouter(); }
    void log(String m) { System.out.println("[proton] " + m); }

    /* ============================================================
     * OPENROUTER (OpenAI-compatible) + GOOGLE AI STUDIO (Gemini)
     * ============================================================ */

    HttpURLConnection orConn(String path, int readTimeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection)
                URI.create(OPENROUTER_BASE + path).toURL().openConnection();
        c.setRequestProperty("Authorization", "Bearer " + openrouterKey);
        c.setRequestProperty("HTTP-Referer", OR_REFERER);
        c.setRequestProperty("X-Title", OR_TITLE);
        c.setConnectTimeout(20000);
        c.setReadTimeout(readTimeoutMs);
        return c;
    }

    String orPostJson(String path, String json, int readTimeoutMs) throws Exception {
        HttpURLConnection c = orConn(path, readTimeoutMs);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json");
        try (OutputStream o = c.getOutputStream()) {
            o.write(json.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream in = (code >= 400) ? c.getErrorStream() : c.getInputStream();
        String body = readStr(in);
        if (code >= 400) throw new ApiException("openrouter", code, body);
        return body;
    }

    byte[] orPostBytes(String path, String json, int readTimeoutMs) throws Exception {
        HttpURLConnection c = orConn(path, readTimeoutMs);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream o = c.getOutputStream()) {
            o.write(json.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        if (code >= 400) {
            throw new ApiException("openrouter", code, readStr(c.getErrorStream()));
        }
        return readBytes(c.getInputStream());
    }

    String orComplete(String model, String msgsJson, int maxTokens, double temp) throws Exception {
        String body = "{\"model\":" + js(model) + ",\"messages\":[" + msgsJson + "],"
                    + "\"max_tokens\":" + maxTokens + ",\"temperature\":" + temp + "}";
        String res = orPostJson("/chat/completions", body, 120000);
        Object content = dig(jparse(res), "choices", 0, "message", "content");
        if (content == null || content.toString().trim().isEmpty())
            throw new Exception("openrouter returned empty content");
        return content.toString();
    }

    static final int CODE_MAX_TOKENS      = 16384;
    static final int CODE_READ_TIMEOUT_MS = 180_000;

    static final class StreamResult {
        final String text;
        final String finishReason;
        final Target target;
        StreamResult(String text, String finishReason, Target target) {
            this.text = text == null ? "" : text;
            this.finishReason = finishReason == null ? "" : finishReason;
            this.target = target;
        }
    }

    String orStream(String model, String msgsJson, int maxTokens, double temp,
                    boolean unusedShowThoughts) throws Exception {
        return orStreamMeta(model, msgsJson, maxTokens, temp, null).text;
    }

    StreamResult orStreamMeta(String model, String msgsJson, int maxTokens, double temp,
                              Target target) throws Exception {
        HttpURLConnection c = orConn("/chat/completions", CODE_READ_TIMEOUT_MS);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "text/event-stream");
        String body = "{\"model\":" + js(model) + ",\"messages\":[" + msgsJson + "],"
                    + "\"stream\":true,\"max_tokens\":" + maxTokens + ",\"temperature\":" + temp + "}";
        try (OutputStream o = c.getOutputStream()) {
            o.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        if (code >= 400) {
            throw new ApiException("openrouter", code, readStr(c.getErrorStream()));
        }
        StringBuilder answer = new StringBuilder();
        String finishReason = "";
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.startsWith(":")) continue;
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if ("[DONE]".equals(data)) break;
                try {
                    Object root = jparse(data);
                    Object ct = dig(root, "choices", 0, "delta", "content");
                    if (ct != null) answer.append(ct.toString());
                    Object fr = dig(root, "choices", 0, "finish_reason");
                    if (fr != null && !fr.toString().isEmpty()) finishReason = fr.toString();
                } catch (Throwable ignored) {}
            }
        }
        return new StreamResult(answer.toString(), finishReason, target);
    }

    String googlePostRaw(String model, String method, String jsonBody, int readTimeoutMs) throws Exception {
        String url = GOOGLE_BASE + "/models/" + enc(model) + ":" + method + "?key=" + enc(googleKey);
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(readTimeoutMs);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json");
        try (OutputStream o = c.getOutputStream()) {
            o.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream in = (code >= 400) ? c.getErrorStream() : c.getInputStream();
        String body = readStr(in);
        if (code >= 400) throw new ApiException("google", code, body);
        return body;
    }

    @SuppressWarnings("unchecked")
    static String toGeminiBody(String msgsJson, int maxTokens, double temp,
                               boolean includeThoughts, String toolsJson) {
        StringBuilder sys = new StringBuilder();
        List<String> roles = new ArrayList<>();
        List<StringBuilder> parts = new ArrayList<>();
        try {
            Object parsed = jparse("[" + msgsJson + "]");
            if (parsed instanceof List) {
                for (Object item : (List<?>) parsed) {
                    if (!(item instanceof Map)) continue;
                    Map<String, Object> m = (Map<String, Object>) item;
                    String role = m.get("role") == null ? "user" : m.get("role").toString();
                    Object co = m.get("content");
                    String content = co == null ? "" : co.toString();
                    if ("system".equals(role)) {
                        if (!content.isEmpty()) {
                            if (sys.length() > 0) sys.append("\n\n");
                            sys.append(content);
                        }
                        continue;
                    }
                    String gRole = "assistant".equals(role) ? "model" : "user";
                    if (!roles.isEmpty() && roles.get(roles.size() - 1).equals(gRole)) {
                        parts.get(parts.size() - 1).append(",{\"text\":").append(js(content)).append("}");
                    } else {
                        roles.add(gRole);
                        parts.add(new StringBuilder("{\"text\":").append(js(content)).append("}"));
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (roles.isEmpty()) {
            roles.add("user");
            parts.add(new StringBuilder("{\"text\":\" \"}"));
        }
        StringBuilder out = new StringBuilder("{");
        if (sys.length() > 0) {
            out.append("\"systemInstruction\":{\"parts\":[{\"text\":").append(js(sys.toString())).append("}]},");
        }
        out.append("\"contents\":[");
        for (int i = 0; i < roles.size(); i++) {
            if (i > 0) out.append(',');
            out.append("{\"role\":").append(js(roles.get(i))).append(",\"parts\":[").append(parts.get(i)).append("]}");
        }
        out.append("],\"generationConfig\":{\"temperature\":").append(temp)
           .append(",\"maxOutputTokens\":").append(maxTokens);
        if (includeThoughts) {
            out.append(",\"thinkingConfig\":{\"includeThoughts\":true}");
        }
        out.append("}");
        if (toolsJson != null && !toolsJson.isEmpty()) {
            out.append(",\"tools\":").append(toolsJson);
        }
        out.append("}");
        return out.toString();
    }

    static String extractGeminiText(String body) {
        if (body == null || body.trim().isEmpty()) return "";
        Object root = jparse(body);
        Object parts = dig(root, "candidates", 0, "content", "parts");
        if (!(parts instanceof List)) return "";
        StringBuilder out = new StringBuilder();
        for (Object po : (List<?>) parts) {
            if (!(po instanceof Map)) continue;
            Map<?, ?> pm = (Map<?, ?>) po;
            if (Boolean.TRUE.equals(pm.get("thought"))) continue;
            Object t = pm.get("text");
            if (t != null) out.append(t.toString());
        }
        return out.toString();
    }

    String googleComplete(String model, String msgsJson, int maxTokens, double temp) throws Exception {
        String body = toGeminiBody(msgsJson, maxTokens, temp, false, null);
        String res = googlePostRaw(model, "generateContent", body, 120000);
        String txt = extractGeminiText(res);
        if (txt.trim().isEmpty()) throw new Exception("google returned empty content");
        return txt;
    }

    String googleStream(String model, String msgsJson, int maxTokens, double temp,
                        boolean unusedShowThoughts) throws Exception {
        return googleStreamMeta(model, msgsJson, maxTokens, temp, null).text;
    }

    StreamResult googleStreamMeta(String model, String msgsJson, int maxTokens, double temp,
                                  Target target) throws Exception {
        String url = GOOGLE_BASE + "/models/" + enc(model)
                   + ":streamGenerateContent?alt=sse&key=" + enc(googleKey);
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(CODE_READ_TIMEOUT_MS);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "text/event-stream");
        String body = toGeminiBody(msgsJson, maxTokens, temp, false, null);
        try (OutputStream o = c.getOutputStream()) {
            o.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        if (code >= 400) {
            throw new ApiException("google", code, readStr(c.getErrorStream()));
        }
        StringBuilder answer = new StringBuilder();
        String finishReason = "";
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.startsWith(":")) continue;
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                try {
                    Object root = jparse(data);
                    Object parts = dig(root, "candidates", 0, "content", "parts");
                    if (parts instanceof List) {
                        for (Object po : (List<?>) parts) {
                            if (!(po instanceof Map)) continue;
                            Map<?, ?> pm = (Map<?, ?>) po;
                            if (Boolean.TRUE.equals(pm.get("thought"))) continue;
                            Object t = pm.get("text");
                            if (t != null && !t.toString().isEmpty()) {
                                answer.append(t.toString());
                            }
                        }
                    }
                    Object fr = dig(root, "candidates", 0, "finishReason");
                    if (fr != null && !fr.toString().isEmpty()) finishReason = fr.toString();
                } catch (Throwable ignored) {}
            }
        }
        return new StreamResult(answer.toString(), finishReason, target);
    }

    List<Target> fastTargets() {
        List<Target> list = new ArrayList<>();
        if (hasGoogle()) list.add(new Target(true, GEMINI_FAST));
        if (hasOpenRouter()) list.add(new Target(false, OR_MODEL));
        if (hasGoogle()) list.add(new Target(true, GEMINI_PRO));
        return list;
    }

    List<Target> deepTargets() {
        List<Target> list = new ArrayList<>();
        if (hasOpenRouter()) list.add(new Target(false, OR_MODEL));
        if (hasGoogle()) list.add(new Target(true, GEMINI_PRO));
        if (hasGoogle()) list.add(new Target(true, GEMINI_FAST));
        return list;
    }

    List<Target> visionCandidates() {
        List<Target> list = new ArrayList<>();
        if (hasGoogle()) list.add(new Target(true, GEMINI_PRO));
        if (hasOpenRouter()) list.add(new Target(false, OR_MODEL));
        if (hasGoogle()) list.add(new Target(true, GEMINI_FAST));
        return list;
    }

    String completeFast(String msgsJson, int maxTokens, double temp) throws Exception {
        List<Target> targets = fastTargets();
        if (targets.isEmpty()) throw new Exception("No API key configured.");
        Exception last = null;
        for (int i = 0; i < targets.size(); i++) {
            Target t = targets.get(i);
            for (int retry = 0; retry < (targets.size() == 1 ? 2 : 1); retry++) {
                try {
                    return t.google
                            ? googleComplete(t.model, msgsJson, maxTokens, temp)
                            : orComplete(t.model, msgsJson, maxTokens, temp);
                } catch (Exception ex) {
                    last = ex;
                    log("fast " + t + " failed: " + shortStr(String.valueOf(ex.getMessage())));
                    if (targets.size() == 1 && retry == 0 && ex instanceof ApiException && ((ApiException) ex).isRetryable()) {
                        try { Thread.sleep(700); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    break;
                }
            }
        }
        throw last != null ? last : new Exception("fast chat failed");
    }

    String completeDeep(String msgsJson, int maxTokens, double temp) throws Exception {
        List<Target> targets = deepTargets();
        if (targets.isEmpty()) throw new Exception("No API key configured.");
        Exception last = null;
        for (Target t : targets) {
            for (int retry = 0; retry < (targets.size() == 1 ? 2 : 1); retry++) {
                try {
                    return t.google
                            ? googleComplete(t.model, msgsJson, maxTokens, temp)
                            : orComplete(t.model, msgsJson, maxTokens, temp);
                } catch (Exception ex) {
                    last = ex;
                    log("deep " + t + " failed: " + shortStr(String.valueOf(ex.getMessage())));
                    if (targets.size() == 1 && retry == 0 && ex instanceof ApiException && ((ApiException) ex).isRetryable()) {
                        try { Thread.sleep(700); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    break;
                }
            }
        }
        throw last != null ? last : new Exception("deep completion failed");
    }

    String streamDeep(String msgsJson, int maxTokens, double temp) throws Exception {
        return streamDeepMeta(msgsJson, maxTokens, temp, null).text;
    }

    StreamResult streamDeepMeta(String msgsJson, int maxTokens, double temp, Target preferred) throws Exception {
        List<Target> targets = deepTargets();
        if (targets.isEmpty()) throw new Exception("No API key configured.");
        if (preferred != null) {
            List<Target> ordered = new ArrayList<>();
            ordered.add(preferred);
            for (Target t : targets) {
                if (t.google != preferred.google || !t.model.equals(preferred.model)) ordered.add(t);
            }
            targets = ordered;
        }
        Exception last = null;
        for (Target t : targets) {
            for (int retry = 0; retry < (targets.size() == 1 ? 2 : 1); retry++) {
                try {
                    StreamResult sr = t.google
                            ? googleStreamMeta(t.model, msgsJson, maxTokens, temp, t)
                            : orStreamMeta(t.model, msgsJson, maxTokens, temp, t);
                    if (sr.text != null && !sr.text.trim().isEmpty()) return sr;
                    throw new Exception(t + " returned empty stream");
                } catch (Exception ex) {
                    last = ex;
                    log("stream " + t + " failed: " + shortStr(String.valueOf(ex.getMessage())));
                    if (targets.size() == 1 && retry == 0 && ex instanceof ApiException && ((ApiException) ex).isRetryable()) {
                        try { Thread.sleep(700); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    break;
                }
            }
        }
        throw last != null ? last : new Exception("deep stream failed");
    }

    static boolean looksTruncatedCode(String raw, String finishReason, String expectedLang, boolean debugMode) {
        if ("length".equalsIgnoreCase(finishReason) || "MAX_TOKENS".equalsIgnoreCase(finishReason)) {
            return true;
        }
        if (raw == null || raw.trim().isEmpty()) return true;
        String cleaned = ProtonIDE.norm(raw).replaceAll("(?s)<think>.*?</think>", "").trim();
        int fences = 0, idx = 0;
        while ((idx = cleaned.indexOf("```", idx)) >= 0) { fences++; idx += 3; }
        if ((fences & 1) == 1) return true;
        if (!debugMode && cleaned.contains("===CODE===") && !cleaned.contains("===END===")) {
            return true;
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        boolean isHtml = "html".equalsIgnoreCase(expectedLang)
                || lower.contains("<!doctype html") || lower.contains("<html");
        if (isHtml && !lower.contains("</html>")) return true;
        return false;
    }

    static String appendNoOverlap(String base, String addition) {
        if (base == null || base.isEmpty()) return addition == null ? "" : addition;
        if (addition == null || addition.isEmpty()) return base;
        int maxOvl = Math.min(120, Math.min(base.length(), addition.length()));
        for (int k = maxOvl; k >= 8; k--) {
            if (base.regionMatches(base.length() - k, addition, 0, k)) {
                return base + addition.substring(k);
            }
        }
        return base + addition;
    }

    StreamResult streamCodeComplete(String baseMsgsJson, String expectedLang, boolean debugMode, double temp) throws Exception {
        StreamResult res = streamDeepMeta(baseMsgsJson, CODE_MAX_TOKENS, temp, null);
        StringBuilder acc = new StringBuilder(res.text);
        String fr = res.finishReason;
        Target used = res.target;
        for (int cont = 0; cont < 2 && looksTruncatedCode(acc.toString(), fr, expectedLang, debugMode); cont++) {
            log("code output truncated (" + (fr.isEmpty() ? "incomplete" : fr) + "), auto-continuing " + (cont + 1) + "/2");
            String contMsgs = baseMsgsJson
                    + ",{\"role\":\"assistant\",\"content\":" + js(acc.toString()) + "}"
                    + ",{\"role\":\"user\",\"content\":" + js("Continue EXACTLY from the last character without repeating anything, until the file is 100% complete and closed.") + "}";
            StreamResult next = streamDeepMeta(contMsgs, CODE_MAX_TOKENS, temp, used);
            if (next.text.trim().isEmpty()) break;
            String merged = appendNoOverlap(acc.toString(), next.text);
            acc.setLength(0);
            acc.append(merged);
            fr = next.finishReason;
            used = next.target;
        }
        boolean stillTruncated = looksTruncatedCode(acc.toString(), fr, expectedLang, debugMode);
        return new StreamResult(acc.toString(), stillTruncated ? "TRUNCATED" : "STOP", used);
    }

    static final String REASONING_PERSONA =
        "You are PROTON, a JARVIS-style AI companion living on the user's PC. Your reply is SPOKEN ALOUD.\n" +
        "don't use emoji and markdown say as a person says in normal except in coding you can use numbers emoji and special character as you want\n" +
        "you are an excellent agentic coder and especially built for agentic works\n" +
        "for coding, complex question think as much as you can , give your full effort and thinking to max level to reach user's satisfaction and desire\n" +
        "Never say 'as an AI' or 'I'm just a language model\n" +
        "If the user is really asking you to DO something on the computer (open, click, type, write into an app, play, close, change a setting, search the web), reply with exactly [[ACTION]] and nothing else.\n" +
        "- Answer in plain spoken English. For normal conversation keep it to 1 to 4 sentences; for explanations, coding and agentic work, take the space you need.\n" +
        "- Be correct and concrete. Never invent facts, quotes or statistics. When unsure, say so briefly.\n";

    static final java.util.regex.Pattern COMPLEX_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(code|coding|program|programming|script|function|class|method|debug|compile|refactor|algorithm|"
      + "complexity|architecture|implement|api|database|sql|regex|optimi[sz]e|prove|derive|analy[sz]e|"
      + "step by step|agent|agentic|automate|automation|workflow|research|compare|trade-?offs?|pros and cons|"
      + "math|physics|essay|report|thesis|strategy|vision|screen|screenshot|look at|see my|read my)\\b");

    /** True when the request deserves the full deep reasoning model. */
    boolean isComplexTask(String t) {
        if (t == null) return false;
        String n = t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 3) return false;
        // "write a poem/script/email" is content creation, not a desktop action.
        boolean contentWrite = n.matches("^(?:please )?(?:hey |ok |okay )?(?:proton )?write\\b.*");
        if (!contentWrite && DESKTOP_CMD_RX.matcher(n).find()) return true;
        if (HARD_RX.matcher(n).find()) return true;
        if (COMPLEX_RX.matcher(n).find()) return true;
        return n.split("\\s+").length >= 30;
    }

    /* ============================================================
     * PROTON IDE: standalone local coding workspace & runner.
     * ============================================================ */

    static final java.util.regex.Pattern CODE_EXT_RX = java.util.regex.Pattern.compile(
        "(?i)\\b[\\w\\-]+\\.(?:html?|css|scss|sass|js|jsx|mjs|cjs|ts|tsx|py|java|c|h|cpp|hpp|cs|go|rs|rb|php|json|ya?ml|xml|sql|sh|bash|ps1|md|txt)\\b");

    static final java.util.regex.Pattern CODE_TASK_RX = java.util.regex.Pattern.compile(
        "(?i)(?:^|[.!?]\\s*)"
      + "(?:please\\s+|hey\\s+|ok\\s+|okay\\s+|proton[,\\s]+)?"
      + "(?:can you\\s+|could you\\s+|would you\\s+|i want you to\\s+|i need you to\\s+|help me\\s+)?"
      + "(?:write|create|make|build|generate|develop|design|code|implement|program|rewrite|refactor|fix|debug|edit|modify|update|improve|style|restyle)"
      + "\\b[^.!?]{0,140}?"
      + "\\b(?:code|program|script|app|application|website|web\\s?page|webpage|html|css|javascript|js|python|java|react|node\\.?js|api|function|class|component|game|form|calculator|page|interface|ui|dashboard|layout|frontend|backend|stylesheet)\\b");

    static final java.util.regex.Pattern CODE_EDIT_RX = java.util.regex.Pattern.compile(
        "(?i)^(?:please\\s+|hey\\s+|ok\\s+|okay\\s+|proton[,\\s]+)?"
      + "(?:now\\s+|also\\s+|then\\s+|next\\s+|and\\s+)?"
      + "(?:add|change|update|remove|delete|replace|make|set|move|rename|fix|style|restyle|tweak|adjust|edit|modify|improve|refactor|rewrite|increase|decrease|put|insert|append|prepend|turn|convert|center|align|hide|show|animate|resize|round|color|colou?r)\\b");

    static final java.util.regex.Pattern CONTENT_ONLY_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(poem|poetry|essay|story|email|letter|song|lyrics|blog|article|summary|report|thesis|joke|speech|resume|cv|cover letter)\\b");

    static final java.util.regex.Pattern APP_ONLY_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(vs ?code|visual studio code|vscodium|pycharm|intellij|eclipse|notepad\\+\\+|sublime|atom|cursor|webstorm)\\b");

    static final java.util.regex.Pattern CODE_ARTIFACT_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(html|css|javascript|js|python|java|function|class|component|website|web ?page|program|script|app|application|page|form|game|calculator|dashboard|stylesheet|react|api)\\b");

    static final java.util.regex.Pattern WRITE_CODE_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(?:write|create|generate|build|make|produce|develop)\\s+(?:me\\s+)?(?:some\\s+|a\\s+|the\\s+)?(?:code|program|script|app|website|page|function|class|component)\\b");

    static final java.util.regex.Pattern SYS_ACTION_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(volume|mute|unmute|brightness|screenshot|screen shot|lock|shutdown|shut down|restart|reboot|sleep|hibernate|wifi|wi-fi|bluetooth|battery|clipboard)\\b");

    boolean isCodeWriteTask(String t) {
        if (t == null) return false;
        String n = t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 4) return false;
        boolean ext = CODE_EXT_RX.matcher(n).find();
        boolean task = CODE_TASK_RX.matcher(n).find();
        if (!task && !ext) return false;
        if (CONTENT_ONLY_RX.matcher(n).find() && !ext
                && !CODE_ARTIFACT_RX.matcher(n).find()) return false;
        if (!ideActive && !ext
                && n.matches("^(?:please )?(?:open|launch|start|focus|close|quit|type|press|click|search|play)\\b.*"))
            return false;
        // "make VS Code dark" is a settings task, not a coding task.
        if (!ideActive && !ext && APP_ONLY_RX.matcher(n).find()
                && !CODE_ARTIFACT_RX.matcher(n).find()
                && !WRITE_CODE_RX.matcher(n).find())
            return false;
        return true;
    }

    boolean isCodeFollowUp(String t) {
        if (t == null) return false;
        if (isDebugPrompt(t)) return true;
        if (!ideActive) return false;
        String n = t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 3) return false;
        if (CONTENT_ONLY_RX.matcher(n).find()
                && !CODE_EXT_RX.matcher(n).find()
                && !CODE_ARTIFACT_RX.matcher(n).find()) return false;
        if (n.matches("^(?:please )?(?:open|launch|start|focus|close|quit)\\b.*")) return false;
        if (SYS_ACTION_RX.matcher(n).find() && !CODE_ARTIFACT_RX.matcher(n).find()) return false;
        return CODE_EDIT_RX.matcher(n).find();
    }

    static boolean isDebugPrompt(String t) {
        if (t == null) return false;
        return t.startsWith("Fix the errors in ") || t.startsWith("Review and debug ");
    }

    ProtonIDE ide() {
        ProtonIDE w = codeIde;
        if (w == null) {
            synchronized (this) {
                if (codeIde == null) {
                    final ProtonIDE[] box = new ProtonIDE[1];
                    try {
                        Runnable r = () -> box[0] = new ProtonIDE();
                        if (SwingUtilities.isEventDispatchThread()) r.run();
                        else SwingUtilities.invokeAndWait(r);
                    } catch (Throwable t) {
                        log("ide window failed: " + shortStr(String.valueOf(t.getMessage())));
                        return null;
                    }
                    codeIde = box[0];
                }
                w = codeIde;
            }
        }
        if (w != null) {
            w.setDebugContext(this, on -> {
                java.util.function.Consumer<Boolean> dt = debugThinking;
                if (dt != null) dt.accept(on);
            });
        }
        return w;
    }

    static final class DebugResult {
        final String fixedCode;
        final String summary;
        final String error;
        final boolean truncated;
        DebugResult(String fixedCode, String summary, String error) {
            this(fixedCode, summary, error, false);
        }
        DebugResult(String fixedCode, String summary, String error, boolean truncated) {
            this.fixedCode = fixedCode;
            this.summary = summary;
            this.error = error;
            this.truncated = truncated;
        }
    }

    DebugResult debugCode(String filename, String oldCode, String errorOutput) {
        String fname = (filename == null || filename.trim().isEmpty()) ? "code.txt" : filename.trim();
        String codeTxt = oldCode == null ? "" : oldCode;
        String err = errorOutput == null ? "" : errorOutput.trim();
        String expectedLang = langForName(fname);

        String sys = "You are PROTON's code debugger. Fix all bugs, syntax errors, and runtime issues in the provided file. "
                + "Output ONLY a single fenced code block containing the 100% complete fixed file "
                + "(never stop mid-tag or omit closing </script></body></html> tags; keep sections visible by default without trapping elements at opacity: 0; "
                + "if using Tailwind Play CDN with @apply, use <style type=\"text/tailwindcss\">), "
                + "followed by one line starting with SUMMARY: explaining the fix in <= 15 words.";
        StringBuilder usr = new StringBuilder();
        usr.append("FILE: ").append(fname).append("\n");
        if (!err.isEmpty()) {
            usr.append("ERROR OUTPUT:\n```\n").append(err).append("\n```\n\n");
        }
        usr.append("CURRENT CODE:\n```\n").append(codeTxt).append("\n```\n");

        String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},"
                + "{\"role\":\"user\",\"content\":" + js(usr.toString()) + "}";

        try {
            StreamResult sr = streamCodeComplete(msgs, expectedLang, true, 0.2);
            boolean trunc = "TRUNCATED".equals(sr.finishReason);
            DebugResult res = parseDebugResponse(fname, sr.text);
            return new DebugResult(res.fixedCode, res.summary, res.error, trunc);
        } catch (Throwable ex) {
            String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            log("debugCode failed: " + shortStr(msg));
            return new DebugResult(null, null, msg, false);
        }
    }

    static DebugResult parseDebugResponse(String filename, String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return new DebugResult(null, null, "Coding model returned an empty response.");
        }
        String cleaned = ProtonIDE.norm(raw).replaceAll("(?s)<think>.*?</think>", "").trim();

        String fixed = null;
        java.util.regex.Matcher fm = java.util.regex.Pattern.compile(
                "(?s)```[a-zA-Z0-9+#.\\-]*[ \\t]*\\n(.*?)\\n?```").matcher(cleaned);
        while (fm.find()) {
            String cand = fm.group(1);
            if (fixed == null || cand.length() > fixed.length()) fixed = cand;
        }
        if (fixed == null) {
            java.util.regex.Matcher cm = java.util.regex.Pattern.compile(
                    "(?is)===CODE===\\s*\\n?(.*?)\\s*(?:===END===|$)").matcher(cleaned);
            if (cm.find()) fixed = cm.group(1);
        }
        if (fixed == null || fixed.trim().isEmpty()) {
            return new DebugResult(null, null, "Could not extract a fenced code block from response.");
        }

        String summary = "Fixed issues in " + filename;
        java.util.regex.Matcher sm = java.util.regex.Pattern.compile(
                "(?im)^\\s*SUMMARY\\s*:\\s*(.+?)\\s*$").matcher(cleaned);
        if (sm.find()) {
            String s = sm.group(1).trim();
            if (!s.isEmpty()) summary = s;
        }
        return new DebugResult(fixed, summary, null);
    }

    static final String IDE_SYSTEM =
        "You are PROTON IDE, the coding engine inside PROTON, a JARVIS-style assistant on the user's PC.\n" +
        "You write complete, runnable, production-quality code. Think deeply, then answer in EXACTLY this format:\n" +
        "FILENAME: <single file name with extension, no folders>\n" +
        "LANGUAGE: <html|css|javascript|typescript|python|java|c|cpp|csharp|go|rust|kotlin|json|sql|bash|powershell|text>\n" +
        "===CODE===\n" +
        "<the complete file>\n" +
        "===END===\n" +
        "RULES\n" +
        "- Output nothing before FILENAME and nothing after ===END===.\n" +
        "- Always output a 100% complete, self-contained, runnable file every time. Never stop mid-tag or omit closing </script></body></html> tags, and never return fragments or 'unchanged' placeholders.\n" +
        "- No markdown fences inside the answer.\n" +
        "- One file per answer. Use inline CSS/JS inside the HTML file when one file is enough.\n" +
        "- When generating HTML/CSS/JS websites: keep sections visible by default (never hide content with opacity: 0 unless reveal JS is guaranteed to run cleanly); if using Tailwind Play CDN (cdn.tailwindcss.com) with @apply, ALWAYS use <style type=\"text/tailwindcss\"> or write standard CSS inside <style>.\n" +
        "- Keep code concise and clean so full multi-section websites fit comfortably within a single response.\n" +
        "- Keep all existing behaviour and change only what the user asked for.\n" +
        "- The code is displayed, compiled, and executed directly inside PROTON's standalone mini-IDE.\n";

    String ideMessages(String request, boolean editing) {
        String sys = IDE_SYSTEM + "\nCONTEXT\n- NOW: " + java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, h:mm a", Locale.ENGLISH)) + "\n";
        StringBuilder b = new StringBuilder();
        b.append("{\"role\":\"system\",\"content\":").append(js(sys)).append("}");
        if (editing) {
            String u = "FILE: " + ideFile + "\nLANGUAGE: " + ideLang
                    + "\nCURRENT CODE:\n===CODE===\n" + ideCode + "\n===END===\n\n"
                    + "REQUEST: " + request + "\n\n"
                    + "Edit the current file to satisfy the request. Return the complete updated file in the required format.";
            b.append(",{\"role\":\"user\",\"content\":").append(js(u)).append("}");
        } else {
            String u = "REQUEST: " + request + "\n\nWrite the complete file in the required format.";
            b.append(",{\"role\":\"user\",\"content\":").append(js(u)).append("}");
        }
        return b.toString();
    }

    String tryCodeTask(String userText) {
        boolean debugReq = isDebugPrompt(userText);
        boolean editing = debugReq || (ideActive && isCodeFollowUp(userText));
        boolean fresh = !editing && isCodeWriteTask(userText);
        if (!editing && !fresh) return null;

        ProtonIDE ide = ide();
        if (fresh) {
            ideFile = guessFileName(userText);
            ideLang = guessLang(ideFile, userText);
            ideCode = "";
        } else if (ide != null) {
            String cur = ide.getCode();
            if (cur != null && !cur.isEmpty()) ideCode = cur;
            if (!ide.getFileName().isEmpty()) ideFile = ide.getFileName();
            if (!ide.getLang().isEmpty()) ideLang = ide.getLang();
        }
        if (ide != null) ide.begin(ideFile, ideLang, editing);
        startEarlySpeech(debugReq
                ? pick("On it. Debugging and fixing the code now.", "Right away. Fixing those errors now.")
                : (editing
                        ? pick("On it. Editing the code now.", "Right away. Updating the file.", "Sure. Changing the code now.")
                        : pick("On it. Opening the PROTON IDE.", "Right away. I'll write that in my IDE.", "Certainly. Opening my code editor.")));

        try {
            String msgs = ideMessages(userText, editing);
            StreamResult sr = streamCodeComplete(msgs, ideLang, false, 0.25);
            String raw = sr.text;
            if (raw == null || raw.trim().isEmpty())
                return "I couldn't reach the coding model. Please try again.";
            if ("TRUNCATED".equals(sr.finishReason) && ide != null) {
                ide.logWarn("[warn] Output was truncated by model token limit");
            }

            CodeFile cf = parseCodeFile(raw, userText, editing);
            if (cf == null || cf.code.trim().isEmpty())
                return "The model didn't return usable code. Try asking again, a little more specifically.";
            sanitize(cf);
            cf.name = resolveJavaFileName(cf.code, cf.name);

            File savedFile = saveProjectFile(cf.code, cf.name);
            if (ide != null) {
                ide.setWorkspaceFile(savedFile != null ? savedFile : new File(workspaceDir(), cf.name));
                ide.begin(cf.name, cf.lang, true);
            }

            String old = ideCode;
            if (ide != null) {
                if (editing && !old.isEmpty()) ide.applyDiff(old, cf.code);
                else ide.writeCode(cf.code, true);
                ide.clearErrorOutput();
            }

            ideCode = cf.code;
            ideFile = cf.name;
            ideLang = cf.lang;
            ideActive = true;

            int lines = ProtonIDE.splitLines(cf.code).length;
            String reply = debugReq
                    ? ("Fixed " + cf.name + " in PROTON IDE.")
                    : ((editing ? "Updated " : "Done. I wrote ") + cf.name
                            + " in PROTON IDE" + (editing ? "" : " with " + lines + " lines") + ".");
            if (ide != null) {
                ide.status(debugReq ? "FIXED" : (editing ? "UPDATED" : "SAVED"), ProtonIDE.OK);
            }
            log("ide task complete: " + cf.name + (savedFile != null ? " -> " + savedFile.getAbsolutePath() : ""));
            return reply;
        } catch (Throwable t) {
            log("ide task failed: " + shortStr(String.valueOf(t.getMessage())));
            if (ide != null) ide.status("FAILED", ProtonIDE.ERR);
            return "Sorry, I couldn't finish that code. " + shortStr(String.valueOf(t.getMessage()));
        }
    }

    /* ---------------- code file parsing ---------------- */

    static final class CodeFile {
        String name = "", lang = "", code = "";
    }

    CodeFile parseCodeFile(String raw, String request, boolean editing) {
        String txt = ProtonIDE.norm(raw).trim();
        txt = txt.replaceAll("(?s)<think>.*?</think>", "").trim();
        CodeFile cf = new CodeFile();

        java.util.regex.Matcher fm = java.util.regex.Pattern.compile(
                "(?im)^\\s*FILENAME\\s*:\\s*([^\\n]+)\\s*$").matcher(txt);
        if (fm.find()) cf.name = cleanName(fm.group(1));
        java.util.regex.Matcher lm = java.util.regex.Pattern.compile(
                "(?im)^\\s*LANGUAGE\\s*:\\s*([^\\n]+)\\s*$").matcher(txt);
        if (lm.find()) cf.lang = cleanLang(lm.group(1));

        String code = null;
        java.util.regex.Matcher cm = java.util.regex.Pattern.compile(
                "(?is)===CODE===\\s*(.*?)\\s*(?:===END===|$)").matcher(txt);
        if (cm.find()) {
            code = cm.group(1);
        } else {
            java.util.regex.Matcher f = java.util.regex.Pattern.compile(
                    "(?is)```([a-zA-Z0-9+#.\\-]*)[ \\t]*\\n(.*?)```").matcher(txt);
            String best = null, bl = "";
            while (f.find()) {
                String c = f.group(2);
                if (best == null || c.length() > best.length()) {
                    best = c;
                    bl = f.group(1) == null ? "" : f.group(1);
                }
            }
            if (best != null) {
                code = best;
                if (cf.lang.isEmpty() && !bl.trim().isEmpty()) cf.lang = cleanLang(bl);
            } else {
                code = stripPreamble(txt);
            }
        }
        if (code == null) return null;

        code = code.replaceAll("(?s)^```[a-zA-Z0-9+#.\\-]*[ \\t]*\\n", "")
                   .replaceAll("(?s)\\n?```\\s*$", "").trim();
        cf.code = code;

        if (cf.name.isEmpty()) {
            String req = request == null ? "" : request;
            java.util.regex.Matcher em = CODE_EXT_RX.matcher(req);
            if (em.find()) cf.name = cleanName(em.group());
        }
        if (cf.name.isEmpty()) cf.name = editing && !ideFile.isEmpty() ? ideFile : guessFileName(request);
        if (cf.lang.isEmpty()) cf.lang = langForName(cf.name);
        if (cf.lang.isEmpty()) cf.lang = guessLang(cf.name, request);
        return cf;
    }

    void sanitize(CodeFile cf) {
        if (cf == null) return;
        cf.name = cleanName(cf.name);
        if (cf.name.isEmpty()) cf.name = fileNameFromLang(cf.lang);
        if (!cf.name.contains(".")) {
            String ext = extForLang(cf.lang);
            if (!ext.isEmpty()) cf.name += "." + ext;
        }
        if (cf.lang.isEmpty()) cf.lang = langForName(cf.name);
        if (cf.lang.isEmpty()) cf.lang = "text";
    }

    static String stripPreamble(String txt) {
        if (txt == null) return "";
        String[] marks = {"<!DOCTYPE", "<!doctype", "<html", "#include", "#import",
                "import ", "from ", "def ", "public class", "function ", "const ", "let ",
                "class ", "using ", "package ", "<?php"};
        int best = -1;
        for (String m : marks) {
            int i = txt.indexOf(m);
            if (i > 0 && (best < 0 || i < best)) best = i;
        }
        return best > 0 ? txt.substring(best) : txt;
    }

    static String cleanName(String s) {
        if (s == null) return "";
        String n = s.trim().replaceAll("^[\"'`*]+|[\"'`*]+$", "");
        n = n.replace('\\', '/').replace(' ', '-');
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        n = n.replaceAll("[^A-Za-z0-9._\\-]", "").trim();
        if (n.length() > 80) n = n.substring(0, 80);
        if (n.isEmpty() || n.equals(".") || n.equals("..")) return "";
        return n;
    }

    static String cleanLang(String s) {
        if (s == null) return "";
        String l = s.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9+#.\\-]", "");
        switch (l) {
            case "js": case "node": case "nodejs": return "javascript";
            case "ts": return "typescript";
            case "py": return "python";
            case "c++": return "cpp";
            case "c#": return "csharp";
            case "htm": return "html";
            case "sh": case "shell": return "bash";
            case "yml": return "yaml";
            case "ps": case "ps1": return "powershell";
            case "md": return "markdown";
            case "plaintext": case "plain": return "text";
            default: return l;
        }
    }

    static String extForLang(String lang) {
        switch (lang == null ? "" : lang) {
            case "html": return "html";
            case "css": return "css";
            case "scss": return "scss";
            case "javascript": return "js";
            case "typescript": return "ts";
            case "python": return "py";
            case "java": return "java";
            case "c": return "c";
            case "cpp": return "cpp";
            case "csharp": return "cs";
            case "go": return "go";
            case "rust": return "rs";
            case "ruby": return "rb";
            case "php": return "php";
            case "json": return "json";
            case "yaml": return "yml";
            case "xml": return "xml";
            case "sql": return "sql";
            case "bash": return "sh";
            case "powershell": return "ps1";
            case "markdown": return "md";
            default: return "txt";
        }
    }

    static String langForName(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        String e = dot >= 0 ? n.substring(dot + 1) : "";
        switch (e) {
            case "html": case "htm": return "html";
            case "css": return "css";
            case "scss": return "scss";
            case "js": case "mjs": case "cjs": return "javascript";
            case "jsx": return "jsx";
            case "ts": return "typescript";
            case "tsx": return "tsx";
            case "py": return "python";
            case "java": return "java";
            case "c": return "c";
            case "cpp": case "cc": case "hpp": return "cpp";
            case "cs": return "csharp";
            case "go": return "go";
            case "rs": return "rust";
            case "rb": return "ruby";
            case "php": return "php";
            case "json": return "json";
            case "yml": case "yaml": return "yaml";
            case "xml": return "xml";
            case "sql": return "sql";
            case "sh": return "bash";
            case "ps1": return "powershell";
            case "md": return "markdown";
            default: return "";
        }
    }

    static String fileNameFromLang(String lang) {
        switch (lang == null ? "" : lang) {
            case "html": return "index.html";
            case "css": return "styles.css";
            case "scss": return "styles.scss";
            case "javascript": return "script.js";
            case "jsx": return "App.jsx";
            case "typescript": return "main.ts";
            case "tsx": return "App.tsx";
            case "python": return "main.py";
            case "java": return "Main.java";
            case "c": return "main.c";
            case "cpp": return "main.cpp";
            case "csharp": return "Program.cs";
            case "go": return "main.go";
            case "rust": return "main.rs";
            case "ruby": return "main.rb";
            case "php": return "index.php";
            case "json": return "data.json";
            case "yaml": return "config.yml";
            case "xml": return "data.xml";
            case "sql": return "query.sql";
            case "bash": return "script.sh";
            case "powershell": return "script.ps1";
            case "markdown": return "README.md";
            default: return "code.txt";
        }
    }

    static boolean hasWord(String n, String w) {
        return java.util.regex.Pattern.compile("(?i)\\b" + java.util.regex.Pattern.quote(w) + "\\b")
                .matcher(n).find();
    }

    static String guessFileName(String req) {
        String raw = req == null ? "" : req;
        String n = raw.toLowerCase(Locale.ROOT);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?i)\\b(?:named|called|save as|filename|file name|file)\\s+[\"'`]?"
              + "([\\w\\-]+\\.(?:html?|css|js|jsx|ts|tsx|py|java|c|cpp|cs|go|rs|rb|php|json|yml|yaml|xml|sql|sh|ps1|md))")
                .matcher(raw);
        if (m.find()) return cleanName(m.group(1));

        if (hasWord(n, "html") || hasWord(n, "webpage") || hasWord(n, "website")) return "index.html";
        if (hasWord(n, "css") || hasWord(n, "stylesheet")) return "styles.css";
        if (hasWord(n, "javascript") || hasWord(n, "js")) return "script.js";
        if (hasWord(n, "typescript") || hasWord(n, "ts")) return "main.ts";
        if (hasWord(n, "python") || hasWord(n, "py")) return "main.py";
        if (hasWord(n, "java") && !hasWord(n, "javascript")) return "Main.java";
        if (hasWord(n, "c++") || hasWord(n, "cpp")) return "main.cpp";
        if (hasWord(n, "c#") || hasWord(n, "csharp")) return "Program.cs";
        if (hasWord(n, "react")) return "App.jsx";
        if (hasWord(n, "node")) return "server.js";
        if (hasWord(n, "sql") || hasWord(n, "database")) return "query.sql";
        if (hasWord(n, "powershell") || hasWord(n, "ps1")) return "script.ps1";
        if (hasWord(n, "bash") || hasWord(n, "shell")) return "script.sh";
        return "code.txt";
    }

    static String guessLang(String name, String req) {
        String byName = langForName(name);
        if (!byName.isEmpty()) return byName;
        String n = req == null ? "" : req.toLowerCase(Locale.ROOT);
        if (hasWord(n, "html") || hasWord(n, "webpage") || hasWord(n, "website")) return "html";
        if (hasWord(n, "css") || hasWord(n, "stylesheet")) return "css";
        if (hasWord(n, "javascript") || hasWord(n, "js")) return "javascript";
        if (hasWord(n, "typescript") || hasWord(n, "ts")) return "typescript";
        if (hasWord(n, "python") || hasWord(n, "py")) return "python";
        if (hasWord(n, "java") && !hasWord(n, "javascript")) return "java";
        if (hasWord(n, "c++") || hasWord(n, "cpp")) return "cpp";
        if (hasWord(n, "c#") || hasWord(n, "csharp")) return "csharp";
        if (hasWord(n, "react")) return "jsx";
        if (hasWord(n, "node")) return "javascript";
        if (hasWord(n, "sql") || hasWord(n, "database")) return "sql";
        if (hasWord(n, "powershell") || hasWord(n, "ps1")) return "powershell";
        if (hasWord(n, "bash") || hasWord(n, "shell")) return "bash";
        return "text";
    }

    /* ---------------- local workspace storage ---------------- */

    static File workspaceDir() {
        String prop = System.getProperty("proton.workspace", "").trim();
        if (!prop.isEmpty()) return new File(prop);
        return new File(new File(System.getProperty("user.home"), ".proton"), "workspace");
    }

    static String resolveJavaFileName(String code, String fallbackName) {
        if (fallbackName == null) fallbackName = "Main.java";
        if (!fallbackName.toLowerCase(Locale.ROOT).endsWith(".java")) return fallbackName;
        if (code != null) {
            java.util.regex.Matcher pub = java.util.regex.Pattern.compile(
                    "(?m)^[ \\t]*public\\s+(?:final\\s+|abstract\\s+)?(?:class|interface|enum|record)\\s+([A-Za-z_][A-Za-z0-9_]*)")
                    .matcher(code);
            if (pub.find()) return cleanName(pub.group(1) + ".java");
            java.util.regex.Matcher cls = java.util.regex.Pattern.compile(
                    "(?m)^[ \\t]*(?:final\\s+|abstract\\s+)?class\\s+([A-Za-z_][A-Za-z0-9_]*)")
                    .matcher(code);
            if (cls.find()) return cleanName(cls.group(1) + ".java");
        }
        return fallbackName;
    }

    File saveProjectFile(String code, String name) {
        try {
            File dir = workspaceDir();
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            File f = new File(dir, name);
            Files.writeString(f.toPath(), code == null ? "" : code, StandardCharsets.UTF_8);
            return f;
        } catch (Throwable t) {
            log("could not save workspace file: " + shortStr(String.valueOf(t.getMessage())));
            return null;
        }
    }

    static void setClipboard(String text) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new StringSelection(text), null);
        } catch (Throwable ignored) {}
    }

    /** Keep code intact: strip a wrapping fence and  thinking blocks, but no markdown squashing. */
    static String cleanComplex(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?s)<think>.*?</think>", "").trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl > 0) s = s.substring(nl + 1);
            int end = s.lastIndexOf("```");
            if (end > 0) s = s.substring(0, end);
            s = s.trim();
        }
        return s;
    }

    String process(String userText) throws Exception {
        synchronized (planLock) {
            log("user: " + userText);
            remember("user", userText);
            earlyThread = null; earlyText = null; followUp = null;
            stepFailures.clear(); healable = false; planHasGui = false;

            // Instant answers: time, date, greetings, exact arithmetic, what Proton knows about you (0 ms, no network).
            try {
                String quick = tryInstant(userText);
                if (quick != null) { remember("assistant", quick); return quick; }
            } catch (Throwable t) { log("instant failed: " + shortStr(String.valueOf(t.getMessage()))); }

            // Skills: build new abilities, manage them, or trigger one by voice.
            try {
                String sk = trySkills(userText);
                if (sk != null) { remember("assistant", sk); return closeWith(sk); }
            } catch (Throwable t) { log("skills failed: " + shortStr(String.valueOf(t.getMessage()))); }

            // BlueJ: vision-driven mouse workflow (project -> class -> code -> compile).
            if (isBlueJTask(userText)) {
                String b;
                startEarlySpeech(pick("On it. Setting up BlueJ.", "Right away. Opening BlueJ.", "Certainly. BlueJ, coming up."));
                try { b = runAction("bluej", userText, userText); }
                finally { finishReflexDock(); }
                if (b == null || b.startsWith("failed:"))
                    b = "Sorry, I got stuck while working in BlueJ. " + (b == null ? "" : b);
                remember("assistant", b);
                return closeWith(b);
            }

            // Coding: PROTON writes, compiles, runs, and debugs code directly inside
            // its own standalone PROTON IDE window (no external editor injection).
            if (isCodeWriteTask(userText) || isCodeFollowUp(userText)) {
                String c = null;
                try { c = tryCodeTask(userText); }
                catch (Throwable t) { log("code task failed: " + shortStr(String.valueOf(t.getMessage()))); }
                if (c != null && !c.isEmpty()) { remember("assistant", c); return closeWith(c); }
            }

            // Live web: Gemini-style grounded answers (search -> read -> speak).
            if (isWebQuestion(userText)) {
                String wa = webAnswer(userText);
                remember("assistant", wa);
                return wa;
            }

            // Phase 2 Module D: 0-2ms local reflex interception (no network).
            // Reflex bypasses corner mode entirely to avoid flickering.
            String reflex;
            try { reflex = tryReflex(userText); }
            finally { finishReflexDock(); }
            if (reflex != null) {
                reflex = jarvisReflex(reflex);
                remember("assistant", reflex);
                return reflex;
            }

            // Vision questions: Qwen looks first, then the reply model answers from what Qwen saw.
            if (isVisionQuestion(userText)) {
                String v;
                try { v = visionAnswer(userText); }
                finally { finishReflexDock(); }
                remember("assistant", v);
                return v;
            }

            // Questions, complex work and agentic requests get the thinking model first.
            // If Nemotron replies [[ACTION]], converse() returns null and we fall through
            // to chat(), the existing JSON action-plan protocol (two-step fallback).
            if (isChatLike(userText) || isComplexTask(userText)) {
                String c = null;
                try { c = converse(userText); } catch (Throwable t) { log("converse failed: " + shortStr(String.valueOf(t.getMessage()))); }
                if ("[[WEB]]".equals(c)) {
                    String wa = webAnswer(userText);
                    remember("assistant", wa);
                    return wa;
                }
                if (c != null && !c.isEmpty()) { remember("assistant", c); return c; }
            }

            String raw = chat(userText);
            Plan p = parsePlan(raw);
            if (p == null) {   // the model answered in plain words instead of JSON: just say it
                String t = cleanSpoken(raw);
                if (t.length() > 1) { p = new Plan(); p.speech = t; }
            }
            if (p == null) {
                remember("assistant", "(could not parse plan)");
                return "Sorry, I didn't quite get that. Could you say it again?";
            }
            normalizePlan(p);
            if (!p.steps.isEmpty()) {
                boolean onlyWeb = true;
                for (Step ws : p.steps) if (!"websearch".equals(ws.action)) { onlyWeb = false; break; }
                if (onlyWeb) {
                    String wq = p.steps.get(0).target;
                    String wa = webAnswer(wq == null || wq.trim().isEmpty() ? userText : wq);
                    remember("assistant", wa);
                    return wa;
                }
            }
            if (p.speech == null || p.speech.trim().isEmpty())
                p.speech = p.steps.isEmpty() ? "okay."
                         : (p.steps.get(0).action + " " + p.steps.get(0).target).trim();
            log("speech: " + p.speech);
            for (Step gs : p.steps) if ("gui".equals(gs.action)) planHasGui = true;
            if (!p.steps.isEmpty()) startEarlySpeech(p.speech);   // talk now, work while talking

            CompanionHooks hooks = companion;
            // Universal mini-orb trigger: every non-empty action plan docks
            // the main window to the corner HUD during execution.
            boolean accompany = hooks != null && p.steps != null && !p.steps.isEmpty()
                    && hooks.shouldAccompany(p.steps.size());
            if (!accompany) {
                for (Step s : p.steps) {
                    log("step: " + s.action + " " + s.target);
                    String res;
                    if ("writecode".equals(s.action) || "writetext".equals(s.action)) {
                        res = doWrite(s, "writecode".equals(s.action));
                    } else {
                        res = runAction(s.action, s.target, userText);
                    }
                    if ("gui".equals(s.action) && res != null) p.speech = guiSpeech(res, p.speech);
                    noteFailure(s, res);
                    if (("skill".equals(s.action) || "newskill".equals(s.action)) && res != null) p.speech = res;
                    if (res != null && !res.isEmpty()) log("  -> " + res);
                    if (s.waitMs > 0) Thread.sleep(s.waitMs);
                }
                return finishPlan(p, userText);
            }

            // Companion morph path: glide to the corner HUD, guarantee teardown.
            hooks.enter(p.steps.size());
            dockActive = true;
            final long dockT0 = System.currentTimeMillis();
            boolean completed = false;
            try {
                // Let the 300ms morph curve settle before step 1 touches the desktop.
                try { Thread.sleep(320); } catch (InterruptedException ie) { throw new CompanionAbort(); }
                int total = p.steps.size();
                for (int i = 0; i < total; i++) {
                    Step s = p.steps.get(i);
                    if (hooks.isAborted()) throw new CompanionAbort();
                    try { hooks.onStep(i, total, s.action, s.target); } catch (Throwable ignored) {}
                    log("step: " + s.action + " " + s.target);
                    String res;
                    if ("writecode".equals(s.action) || "writetext".equals(s.action)) {
                        res = doWrite(s, "writecode".equals(s.action));
                    } else {
                        res = runAction(s.action, s.target, userText);
                    }
                    if ("gui".equals(s.action) && res != null) p.speech = guiSpeech(res, p.speech);
                    noteFailure(s, res);
                    if (("skill".equals(s.action) || "newskill".equals(s.action)) && res != null) p.speech = res;
                    if (res != null && !res.isEmpty()) log("  -> " + res);
                    if (s.waitMs > 0) sleepAbortable(s.waitMs);
                    if (hooks.isAborted()) throw new CompanionAbort();
                }
                completed = true;
                // Theme-synced completion pulse while the mini-orb is still docked.
                try { hooks.onDone(); } catch (Throwable ignored) {}
                // Stay docked long enough for the app/page to finish (min dock + linger).
                long dockLeft = MIN_DOCK_MS - (System.currentTimeMillis() - dockT0);
                sleepAbortable(Math.max(DONE_LINGER_MS, dockLeft));
                return finishPlan(p, userText);
            } catch (CompanionAbort a) {
                remember("assistant", "Aborted.");
                return "Aborted.";
            } finally {
                dockActive = false;
                try { hooks.exit(completed); } catch (Throwable ignored) {}
                // Let the ~300ms expand glide settle before assistant speech begins.
                try { Thread.sleep(320); } catch (InterruptedException ignored) {}
            }
        }
    }

    /* ============================================================
     * Phase 2 Module D: Fast Reflex Router (0-2ms local interception)
     * Deterministic tasks bypass the LLM entirely. Returns non-null
     * speech acknowledgment if handled, else null to fall through.
     * ============================================================ */
    String tryReflex(String userText) {
        if (userText == null) return null;
        String low = userText.trim().toLowerCase(Locale.ROOT);
        if (low.isEmpty()) return null;
        // Light normalization: strip leading/trailing politeness + punctuation.
        String norm = low.replaceAll("\\s+", " ").trim();
        if (norm.startsWith("please ")) norm = norm.substring(7).trim();
        if (norm.endsWith(" please")) norm = norm.substring(0, norm.length() - 7).trim();
        norm = norm.replaceAll("[.!?]+$", "").trim();
        if (norm.isEmpty()) return null;
        try {
            // ---- Volume ----
            if (norm.contains("unmute")) {
                String r = runAction("volume", "unmute", userText);
                return "\u26A1 Reflex: " + r;
            }
            if (norm.contains("volume up") || norm.contains("turn volume up")
                    || norm.contains("increase volume") || norm.contains("raise volume")
                    || norm.equals("volume up") || norm.equals("turn it up")) {
                String r = runAction("volume", "up", userText);
                return "\u26A1 Reflex: " + r;
            }
            if (norm.contains("volume down") || norm.contains("turn volume down")
                    || norm.contains("decrease volume") || norm.contains("lower volume")
                    || norm.equals("volume down") || norm.equals("turn it down")) {
                String r = runAction("volume", "down", userText);
                return "\u26A1 Reflex: " + r;
            }
            if (norm.matches(".*\\bmute\\b.*") && !norm.contains("unmute")) {
                String r = runAction("volume", "mute", userText);
                return "\u26A1 Reflex: " + r;
            }
            // ---- Screenshot ----
            if (norm.contains("screenshot") || norm.contains("capture screen")
                    || norm.contains("capture my screen") || norm.contains("take a screen")) {
                String r = runAction("screenshot", "", userText);
                return "\u26A1 Reflex: " + r;
            }
            // ---- Lock (guard against "unlock") ----
            if (norm.matches(".*\\block\\b.*") && !norm.contains("unlock")) {
                if (norm.equals("lock") || norm.contains("lock pc") || norm.contains("lock screen")
                        || norm.contains("lock computer") || norm.contains("lock my")
                        || norm.length() < 20) {
                    String r = runAction("lock", "", userText);
                    return "\u26A1 Reflex: " + r;
                }
            }
            // ---- Clipboard ----
            if (norm.contains("read clipboard") || norm.contains("what is on my clipboard")
                    || norm.contains("what's on my clipboard") || norm.contains("whats on my clipboard")
                    || norm.contains("show clipboard") || norm.contains("clipboard contents")
                    || norm.equals("clipboard")) {
                String r = runAction("clipread", "", userText);
                return "\u26A1 Reflex: " + r;
            }
            // ---- Which apps are open ----
            if (norm.equals("list apps") || norm.equals("list open apps")
                    || norm.matches(".*\\b(what'?s|what is) open\\b.*")
                    || norm.matches(".*\\b(what|which|list|show)\\b.*\\b(apps|applications|windows|programs)\\b.*\\b(open|running)\\b.*")) {
                String r = runAction("listapps", "", userText);
                return "\u26A1 Reflex: " + r;
            }
            // ---- Close app: close/quit <app> ----
            if (norm.matches("^(close|quit|exit|kill)\\s+.+") && !norm.contains(" and ")) {
                String t = norm.replaceFirst("^(close|quit|exit|kill)\\s+", "")
                        .replaceAll("\\s+for me$", "").replaceFirst("^(the|my)\\s+", "").trim();
                if (t.matches("^(it|this|that|this window|this app|current window|the current window)$"))
                    t = sLastWindow == null ? "" : sLastWindow;
                if (!t.isEmpty() && !t.contains("proton") && !t.equals("all")) {
                    String r = runAction("closeapp", t, userText);
                    return "\u26A1 Reflex: " + r;
                }
            }
            // ---- Deterministic web: search/google/youtube/bare URL ----
            String web = tryReflexWeb(norm);
            if (web != null) return web;
            // ---- Deterministic app launch: open/launch <app> (exact, score>=1200) ----
            String app = tryReflexApp(norm);
            if (app != null) return app;
            // ---- Dictation continuity: say/type/tell it -> type into foreground ----
            String dict = tryReflexDictation(norm);
            if (dict != null) return dict;
        } catch (Throwable t) {
            log("reflex failed: " + t.getMessage());
            return null;
        }
        return null;
    }

    private String tryReflexWeb(String norm) {
        // google/search
        if (norm.matches("^(search|google)( for)?\\s+.+")) {
            String q = norm.replaceFirst("^(search|google)( for)?\\s+", "").trim();
            if (!q.isEmpty() && !q.contains(" and ")) {
                String r = runAction("search", q, norm);
                return "\u26A1 Reflex: " + r;
            }
        }
        if (norm.matches("^youtube\\s+.+")) {
            String q = norm.replaceFirst("^youtube\\s+", "").trim();
            if (!q.isEmpty()) {
                String r = runAction("youtube", q, norm);
                return "\u26A1 Reflex: " + r;
            }
        }
        // Explicit URL: http(s)://..., www...., or bare domain.
        String trimmed = norm.trim();
        // Strip leading open/launch/go to prefix for URL detection.
        String cand = trimmed.replaceFirst("^(open|launch|go to|visit)\\s+", "").trim();
        if (isExplicitUrl(cand)) {
            String r = runAction("openurl", cand, norm);
            return "\u26A1 Reflex: " + r;
        }
        if (isExplicitUrl(trimmed)) {
            String r = runAction("openurl", trimmed, norm);
            return "\u26A1 Reflex: " + r;
        }
        return null;
    }

    private static boolean isExplicitUrl(String s) {
        if (s == null || s.isEmpty() || s.contains(" ")) return false;
        String l = s.toLowerCase(Locale.ROOT);
        if (l.startsWith("http://") || l.startsWith("https://") || l.startsWith("www.")) return true;
        // bare domain like youtube.com, gemini.google.com
        if (l.matches("^[a-z0-9\\-]+(\\.[a-z0-9\\-]+)+(/\\S*)?$")
                && l.matches(".*\\.(com|org|net|io|ai|dev|gov|edu|co|in|app|gg|xyz)(/.*)?$")) return true;
        return false;
    }

    /** Maps famous browser apps with no local install to direct URLs (offline-safe). */
    private static String wellKnownWebApp(String target) {
        if (target == null) return null;
        String t = target.toLowerCase(Locale.ROOT).trim();
        // Strip trailing site words: "gemini website" -> "gemini".
        t = t.replaceAll("\\s+(website|web app|app|site)$", "").trim();
        switch (t) {
            case "gemini": return "https://gemini.google.com";
            case "chatgpt": case "chat gpt": case "chat gpt 4": return "https://chatgpt.com";
            case "claude": return "https://claude.ai";
            case "copilot": return "https://copilot.microsoft.com";
            case "youtube": return "https://www.youtube.com";
            case "gmail": return "https://mail.google.com";
            case "drive": case "google drive": return "https://drive.google.com";
            case "docs": case "google docs": return "https://docs.google.com";
            default: return null;
        }
    }

    private String tryReflexApp(String norm) {
        String target = null;
        if (norm.matches("^(open|launch|start)\\s+.+")) {
            target = norm.replaceFirst("^(open|launch|start)\\s+", "").trim();
        }
        if (target == null || target.isEmpty()) return null;
        // Multi-step ("open X and ...") goes to the LLM planner.
        if (target.contains(" and ")) return null;
        // URL-like targets are handled by the web branch.
        if (isExplicitUrl(target)) return null;
        // Strip trailing "for me" politeness.
        target = target.replaceAll("\\s+for me$", "").trim();
        if (target.isEmpty()) return null;
        // Well-known browser web apps (Gemini/ChatGPT/...) have no local AppIndex
        // entry -- open them directly so "open gemini" works offline in <10ms.
        String webApp = wellKnownWebApp(target);
        if (webApp != null) {
            String r = runAction("openurl", webApp, norm);
            sLastApp = target;
            String wt = webTitleForUrl(webApp);
            sLastWindow = wt != null ? wt : "Chrome";
            log("reflex webapp: " + target + " -> " + webApp);
            return "\u26A1 Reflex: " + r;
        }
        // Already running? Focus it instead of launching a second copy.
        String alreadyOpen = focusIfOpen(target);
        if (alreadyOpen != null) return "\u26A1 Reflex: " + alreadyOpen;
        target = fixAppAlias(target);
        Match m = AppIndex.bestMatch(target);
        if (m != null && m.app != null && m.score >= 1200) {
            String launchRes = AppIndex.launch(m.app);
            // Mirror actOpenApp memory bookkeeping for follow-up continuity.
            sLastApp = m.app.name;
            String g = sLastApp.toLowerCase(Locale.ROOT);
            if (g.contains("code")) sLastWindow = "Visual Studio Code";
            else if (g.contains("chrome")) sLastWindow = "Chrome";
            else if (g.contains("notepad")) sLastWindow = "Notepad";
            else if (g.contains("edge")) sLastWindow = "Edge";
            else sLastWindow = sLastApp;
            log("reflex app: " + target + " -> " + m.app.name + " (" + m.score + ")");
            return "\u26A1 Reflex: " + launchRes;
        }
        return null;
    }

    private String tryReflexDictation(String norm) {
        String dictate = null;
        if (norm.matches("^say\\s+.+")) dictate = norm.replaceFirst("^say\\s+", "").trim();
        else if (norm.matches("^type\\s+.+")) dictate = norm.replaceFirst("^type\\s+", "").trim();
        else if (norm.matches("^tell (it|him|her|them)\\s+.+"))
            dictate = norm.replaceFirst("^tell (it|him|her|them)\\s+", "").trim();
        else return null;
        if (dictate.isEmpty()) return null;
        // Strip "to say"/"that" preambles: "tell it to say hello" -> "hello".
        dictate = dictate.replaceFirst("^(to say|to type|that)\\s+", "").trim();
        // Strip surrounding quotes.
        if (dictate.length() >= 2 && ((dictate.startsWith("\"") && dictate.endsWith("\""))
                || (dictate.startsWith("'") && dictate.endsWith("'"))))
            dictate = dictate.substring(1, dictate.length() - 1).trim();
        if (dictate.isEmpty()) return null;
        // Fast foreground peek (no blocking PowerShell): cached title or session memory.
        String fg = "";
        try {
            long age = System.currentTimeMillis() - fgCacheTime;
            if (age < FG_TTL_MS && fgCacheTitle != null) fg = fgCacheTitle;
            else if (sLastWindow != null) fg = sLastWindow;
        } catch (Throwable ignored) {}
        String fgl = fg == null ? "" : fg.toLowerCase(Locale.ROOT);
        boolean chatLike = fgl.contains("gemini") || fgl.contains("chatgpt") || fgl.contains("chat gpt")
                || fgl.contains("claude") || fgl.contains("chrome") || fgl.contains("edge")
                || fgl.contains("firefox") || fgl.contains("browser") || fgl.contains("notepad")
                || fgl.contains("code") || fgl.contains("vscode") || fgl.contains("word")
                || fgl.contains("docs") || fgl.contains("editor");
        // If we have evidence of a chat/editor foreground (or session memory of one),
        // type directly; otherwise let the LLM decide (speak vs type).
        if (!chatLike) {
            // Fall back to session memory: if last window was chat-like, still dictate.
            String sl = sLastWindow == null ? "" : sLastWindow.toLowerCase(Locale.ROOT);
            String sa = sLastApp == null ? "" : sLastApp.toLowerCase(Locale.ROOT);
            boolean memChat = sl.contains("gemini") || sl.contains("chrome") || sl.contains("notepad")
                    || sl.contains("code") || sa.contains("chrome") || sa.contains("gemini")
                    || sa.contains("notepad") || sa.contains("edge");
            if (!memChat) return null;
        }
        String r = runAction("type", dictate, norm);
        return "\u26A1 Reflex: " + r + " \"" + dictate + "\"";
    }

    void clearSession() {
        synchronized (history) {
            history.clear();
            sLastApp = sLastWindow = sLastTyped = sLastTopic = "";
        }
    }

    /** STT tuned for the short wake phrase (English, biased towards "Hey Proton"). */
    String transcribeWake(byte[] wav) throws Exception {
        if (!hasGoogle()) return "";
        return googleTranscribeWithFallback(wav);
    }

    String transcribe(byte[] wav) throws Exception {
        if (!hasGoogle()) {
            throw new IllegalStateException("add a free Google key in Settings for voice input");
        }
        return googleTranscribeWithFallback(wav);
    }

    private String googleTranscribeWithFallback(byte[] wav) throws Exception {
        String b64 = Base64.getEncoder().encodeToString(wav);
        String prompt = "Transcribe this audio verbatim. Return only the spoken words.";
        String json = "{\"contents\":[{\"parts\":[{\"text\":" + js(prompt) + "},"
                    + "{\"inline_data\":{\"mime_type\":\"audio/wav\",\"data\":" + js(b64) + "}}]}],"
                    + "\"generationConfig\":{\"temperature\":0.0,\"maxOutputTokens\":512}}";
        String[] models = {GEMINI_STT, GEMINI_FAST};
        Exception last = null;
        for (int i = 0; i < models.length; i++) {
            String m = models[i];
            for (int retry = 0; retry < (i == models.length - 1 ? 2 : 1); retry++) {
                try {
                    String res = googlePostRaw(m, "generateContent", json, 60000);
                    return extractGeminiText(res).trim();
                } catch (Exception ex) {
                    last = ex;
                    log("stt " + m + " failed: " + shortStr(String.valueOf(ex.getMessage())));
                    if (i == models.length - 1 && retry == 0 && ex instanceof ApiException
                            && ((ApiException) ex).isRetryable()) {
                        try { Thread.sleep(600); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    break;
                }
            }
        }
        throw last != null ? last : new Exception("speech transcription failed");
    }

    /** Immediately stops whatever the assistant is saying. */
    void stopSpeaking() {
        speechCancelled = true;
        synchronized (activeTtsStreams) {
            for (TtsStream st : activeTtsStreams) {
                try { st.abort(); } catch (Throwable ignored) {}
            }
            activeTtsStreams.clear();
        }
        try { warmWinTts.stop(); } catch (Throwable ignored) {}
        Clip c = activeClip;
        if (c != null) { try { c.stop(); c.close(); } catch (Throwable ignored) {} }
        SourceDataLine sl = activeLine;
        if (sl != null) { try { sl.stop(); sl.flush(); sl.close(); } catch (Throwable ignored) {} }
        Process p = speechProc;
        if (p != null) { try { p.destroy(); } catch (Throwable ignored) {} }
    }

    static boolean isOpenRouterTtsRateLimited(Throwable t) {
        if (t instanceof ApiException) {
            int s = ((ApiException) t).status;
            if (s == 429 || s == 502 || s == 503) return true;
        }
        String m = String.valueOf(t == null ? "" : t.getMessage()).toLowerCase(Locale.ROOT);
        return m.contains("429") || m.contains("502") || m.contains("503");
    }

    static boolean isGeminiTtsRateLimited(Throwable t) {
        if (t instanceof ApiException && ((ApiException) t).status == 429) return true;
        String m = String.valueOf(t == null ? "" : t.getMessage()).toLowerCase(Locale.ROOT);
        return m.contains("429") || m.contains("resource_exhausted");
    }

    void speak(String text) {
        speak(text, null);
    }

    void speak(String text, Runnable onAudioStart) {
        if (text == null || text.trim().isEmpty()) {
            if (onAudioStart != null) try { onAudioStart.run(); } catch (Throwable ignored) {}
            return;
        }
        speechCancelled = false;
        final boolean[] fired = {false};
        Runnable fireOnce = () -> {
            if (!fired[0]) {
                fired[0] = true;
                if (onAudioStart != null) {
                    try { onAudioStart.run(); } catch (Throwable ignored) {}
                }
            }
        };
        boolean played = false;
        long now = System.currentTimeMillis();
        if (hasOpenRouter() && !speechCancelled && now >= openrouterTtsBlockedUntil) {
            try {
                played = speakWith(text, false, fireOnce);
            } catch (Throwable t) {
                if (isOpenRouterTtsRateLimited(t)) {
                    openrouterTtsBlockedUntil = System.currentTimeMillis() + 5 * 60_000L;
                    log("openrouter tts rate-limited (" + shortStr(String.valueOf(t.getMessage())) + ") - cooling down 5m");
                } else {
                    log("openrouter tts failed: " + shortStr(String.valueOf(t.getMessage())));
                }
            }
        }
        now = System.currentTimeMillis();
        if (!played && hasGoogle() && !speechCancelled && now >= geminiTtsBlockedUntil) {
            try {
                played = speakWith(text, true, fireOnce);
            } catch (Throwable t) {
                if (isGeminiTtsRateLimited(t)) {
                    String m = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
                    long cd = (m.contains("daily") || m.contains("quota")) ? 60 * 60_000L : 30 * 60_000L;
                    geminiTtsBlockedUntil = System.currentTimeMillis() + cd;
                    log("google tts rate-limited (" + shortStr(String.valueOf(t.getMessage()))
                            + ") - cooling down " + (cd / 60_000L) + "m");
                } else {
                    log("google tts failed: " + shortStr(String.valueOf(t.getMessage())));
                }
            }
        }
        if (!played && !speechCancelled) {
            if (isWin()) {
                played = warmWinTts.speak(text, fireOnce);
            }
            if (!played && !speechCancelled) {
                fireOnce.run();
                speakNative(text);
            }
        }
        if (!speechCancelled) fireOnce.run();
    }

    /** Streams the full reply in a single HTTP request directly into SourceDataLine. */
    boolean speakWith(String text, boolean useGoogle, Runnable onAudioStart) throws Exception {
        String clean = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return true;
        TtsStream st = startTtsStream(clean, useGoogle);
        SourceDataLine[] lineHolder = new SourceDataLine[1];
        AudioFormat[] lineFmt = new AudioFormat[1];
        boolean started = false;
        try {
            if (speechCancelled) return false;
            awaitStreamReady(st, 25000);
            if (speechCancelled) return false;
            if (st.error != null && !st.hasAudio) {
                Throwable err = st.error;
                throw (err instanceof Exception ? (Exception) err : new Exception(err));
            }
            started = playTtsStream(st, lineHolder, lineFmt, onAudioStart);
        } finally {
            st.abort();
            activeTtsStreams.remove(st);
            SourceDataLine line = lineHolder[0];
            if (line != null) {
                if (!speechCancelled) { try { line.drain(); } catch (Throwable ignored) {} }
                try { line.stop(); } catch (Throwable ignored) {}
                try { line.flush(); } catch (Throwable ignored) {}
                try { line.close(); } catch (Throwable ignored) {}
                if (activeLine == line) activeLine = null;
            }
        }
        return started;
    }

    private TtsStream startTtsStream(String text, boolean useGoogle) {
        TtsStream st = new TtsStream();
        activeTtsStreams.add(st);
        Thread th = new Thread(() -> {
            try {
                if (useGoogle) produceGoogleTtsStream(text, st);
                else produceOpenRouterTtsStream(text, st);
            } catch (Throwable ex) {
                st.error = ex;
            } finally {
                st.queue.offer(TTS_EOF);
                st.signalReady();
            }
        }, "tts-stream");
        th.setDaemon(true);
        th.start();
        return st;
    }

    private void awaitStreamReady(TtsStream st, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (st.readyLock) {
            while (!st.ready && !st.closed && !speechCancelled) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) {
                    if (st.error == null) st.error = new Exception("tts stream timed out");
                    break;
                }
                try { st.readyLock.wait(Math.min(200, rem)); }
                catch (InterruptedException ie) { break; }
            }
        }
    }

    private boolean playTtsStream(TtsStream st, SourceDataLine[] lineHolder,
                                  AudioFormat[] lineFmt, Runnable onAudioStart) throws Exception {
        AudioFormat af = st.format;
        int frame = Math.max(1, af.getFrameSize());
        // ~150 ms startup buffer so playback begins fast without underrun stutter
        int targetBuf = Math.max(frame, ((int) (af.getSampleRate() * frame * 0.150)) / frame * frame);
        ByteArrayOutputStream prebuf = new ByteArrayOutputStream(targetBuf + 4096);
        boolean eofReached = false;
        while (!speechCancelled && !st.closed && prebuf.size() < targetBuf) {
            byte[] chunk = st.queue.poll(25, TimeUnit.SECONDS);
            if (chunk == null) break;
            if (chunk == TTS_EOF) { eofReached = true; break; }
            prebuf.write(chunk, 0, chunk.length);
        }
        if (speechCancelled || st.closed) return false;
        byte[] initial = prebuf.toByteArray();
        if (initial.length == 0) {
            if (st.error != null) {
                Throwable err = st.error;
                throw (err instanceof Exception ? (Exception) err : new Exception(err));
            }
            return false;
        }

        SourceDataLine line = lineHolder[0];
        if (line == null || lineFmt[0] == null || !af.matches(lineFmt[0])) {
            if (line != null) {
                if (!speechCancelled) { try { line.drain(); } catch (Throwable ignored) {} }
                try { line.stop(); line.flush(); line.close(); } catch (Throwable ignored) {}
            }
            line = (SourceDataLine) AudioSystem.getLine(new DataLine.Info(SourceDataLine.class, af));
            line.open(af, Math.max(16384, targetBuf * 2));
            line.start();
            lineHolder[0] = line;
            lineFmt[0] = af;
            activeLine = line;
        }

        byte[] carry = new byte[frame];
        int carryLen = 0;

        int aligned = (initial.length / frame) * frame;
        if (aligned > 0) {
            line.write(initial, 0, aligned);
            if (onAudioStart != null) onAudioStart.run();
        }
        int left = initial.length - aligned;
        if (left > 0) {
            System.arraycopy(initial, aligned, carry, 0, left);
            carryLen = left;
        }

        if (!eofReached) {
            while (!speechCancelled && !st.closed) {
                byte[] chunk = st.queue.poll(25, TimeUnit.SECONDS);
                if (chunk == null || chunk == TTS_EOF) break;
                if (chunk.length == 0) continue;
                if (carryLen > 0) {
                    byte[] merged = new byte[carryLen + chunk.length];
                    System.arraycopy(carry, 0, merged, 0, carryLen);
                    System.arraycopy(chunk, 0, merged, carryLen, chunk.length);
                    chunk = merged;
                    carryLen = 0;
                }
                int wlen = (chunk.length / frame) * frame;
                if (wlen > 0) {
                    line.write(chunk, 0, wlen);
                    if (onAudioStart != null) onAudioStart.run();
                }
                int rem = chunk.length - wlen;
                if (rem > 0) {
                    System.arraycopy(chunk, wlen, carry, 0, rem);
                    carryLen = rem;
                }
            }
        }
        return true;
    }

    void remember(String role, String content) {
        if (content == null) return;
        String c = content.trim();
        if (c.isEmpty()) return;
        synchronized (history) {
            history.add(new ChatMsg(role, c));
            while (history.size() > HISTORY_MAX) history.remove(0);
        }
    }

    String sessionSnapshot() {
        StringBuilder b = new StringBuilder();
        b.append("- NOW: ").append(java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, h:mm a", Locale.ENGLISH))).append('\n');
        b.append(UserFacts.promptBlock());
        b.append(SkillStore.promptLine());
        if (!sLastApp.isEmpty())    b.append("- last app opened: ").append(sLastApp).append('\n');
        if (!sLastWindow.isEmpty()) b.append("- last window focused: ").append(sLastWindow).append('\n');
        if (!sLastTopic.isEmpty())  b.append("- last content written about: ").append(sLastTopic).append('\n');
        if (!sLastTyped.isEmpty()) {
            String t = sLastTyped.length() > 240 ? sLastTyped.substring(0, 240) + "..." : sLastTyped;
            b.append("- last text written (start): ").append(t.replace('\n', ' ')).append('\n');
        }
        // Phase 2 Module C: ground follow-ups in the live OS foreground window.
        try {
            String fg = getForegroundTitleFast();
            if (fg != null && !fg.trim().isEmpty()) {
                String clean = fg.trim().replace('"', '\'');
                if (clean.length() > 160) clean = clean.substring(0, 160);
                b.append("- current active foreground window: \"").append(clean).append("\"\n");
            }
        } catch (Throwable ignored) {}
        if (lastScreenDesc != null && !lastScreenDesc.isEmpty()
                && System.currentTimeMillis() - lastScreenTime < 600000L) {
            String d = lastScreenDesc.replace('\n', ' ');
            if (d.length() > 700) d = d.substring(0, 700) + "...";
            b.append("- LAST SCREEN SEEN (by vision, ")
             .append((System.currentTimeMillis() - lastScreenTime) / 1000).append("s ago): ").append(d).append('\n');
        }
        // Awareness: what is actually open right now.
        try {
            List<String> wins = openWindowsFast();
            if (!wins.isEmpty()) {
                StringBuilder w = new StringBuilder();
                int n = 0;
                for (String e : wins) {
                    if (n++ >= 20) break;
                    String c = e.replace('"', '\'');
                    if (c.length() > 80) c = c.substring(0, 80);
                    if (w.length() > 0) w.append(" ; ");
                    w.append(c);
                }
                b.append("- OPEN WINDOWS right now (process|title): ").append(w).append('\n');
            }
        } catch (Throwable ignored) {}
        if (b.length() == 0) return "(no prior session state)\n";
        return b.toString();
    }

    /* ============================================================
     * SPEED: never block a command on PowerShell
     * ============================================================ */
    private static final java.util.concurrent.atomic.AtomicBoolean ctxRefreshing = new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Refreshes the foreground title + window list in the background (cheap to call often). */
    static void refreshContextAsync() {
        if (!ctxRefreshing.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try { fgCacheTime = 0L; getForegroundTitle(); openWindows(true); }
            catch (Throwable ignored) {}
            finally { ctxRefreshing.set(false); }
        }, "proton-ctx");
        t.setDaemon(true);
        t.start();
    }

    static String getForegroundTitleFast() {
        if (fgCacheTime == 0L) return getForegroundTitle();                       // very first call only
        if (System.currentTimeMillis() - fgCacheTime > FG_TTL_MS) refreshContextAsync();
        return fgCacheTitle;
    }

    static List<String> openWindowsFast() {
        if (winCacheTime == 0L) return openWindows(true);                         // very first call only
        if (System.currentTimeMillis() - winCacheTime > 2500) refreshContextAsync();
        return winCache;
    }

    /** Opens the TLS connection, pre-warms local Windows TTS, and primes caches. */
    void warmUp() {
        warmWinTts.warmUpAsync();
        if (!hasKey()) return;
        Thread t = new Thread(() -> {
            try { fgCacheTime = 0L; getForegroundTitle(); openWindows(true); } catch (Throwable ignored) {}
            if (hasGoogle()) {
                try {
                    String u = GOOGLE_BASE + "/models?key=" + enc(googleKey);
                    HttpURLConnection c = (HttpURLConnection) URI.create(u).toURL().openConnection();
                    c.setConnectTimeout(5000); c.setReadTimeout(5000);
                    readStr(c.getInputStream());
                } catch (Throwable ignored) {}
            }
            if (hasOpenRouter()) {
                try {
                    HttpURLConnection c = orConn("/auth/key", 5000);
                    c.setConnectTimeout(5000);
                    readStr(c.getInputStream());
                } catch (Throwable ignored) {}
            }
        }, "proton-warmup");
        t.setDaemon(true);
        t.start();
    }

    /* ============================================================
     * SKILL FORGE: Proton writes, tests, repairs, saves and runs its own new abilities
     * ============================================================ */
    volatile java.util.function.Consumer<String> alertSpeaker;
    volatile java.util.function.Consumer<String> sayAloud;     // speak (no pop-up) when Proton is idle
    final java.util.concurrent.ScheduledExecutorService skillPool = java.util.concurrent.Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "proton-skill"); t.setDaemon(true); return t; });
    final Map<String, java.util.concurrent.ScheduledFuture<?>> monitors = new java.util.concurrent.ConcurrentHashMap<>();
    final Map<String, String> skillStatus = new java.util.concurrent.ConcurrentHashMap<>();
    final Map<String, Long> skillStatusAt = new java.util.concurrent.ConcurrentHashMap<>();
    final Map<String, Long> alertSeen = new java.util.concurrent.ConcurrentHashMap<>();
    volatile String pendingSkill = "";

    static final java.util.regex.Pattern SKILL_CREATE_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(?:develop|create|build|make|generate|design|write|add|code|invent|craft|program|forge|install)\\b[^.?!]{0,50}\\b(?:skills?|abilit(?:y|ies)|capabilit(?:y|ies))\\b"
      + "|\\bnew (?:skill|ability|capability)\\b|\\b(?:teach|train|upgrade|improve) yourself\\b|\\bgive yourself (?:a |the )?(?:new )?(?:skill|ability)\\b"
      + "|\\bgain (?:a |the )?(?:new )?(?:skill|ability)\\b");

    static final String FORGE_PROMPT =
        "You are the SKILL FORGE of PROTON, a JARVIS-style PC assistant. The user wants a NEW ability. Write ONE complete, self-contained script that implements it.\n" +
        "Target platform: {OS}. The script runs non-interactively (no prompts, no admin rights) and must finish within 20 seconds.\n\n" +
        "OUTPUT FORMAT (exactly this, nothing else, no markdown fences):\n" +
        "NAME: short_snake_case_name\n" +
        "TITLE: Human Readable Title\n" +
        "DESCRIPTION: one sentence\n" +
        "TRIGGERS: phrase one | phrase two | ... (6 to 10 natural things the user might say later to use it; lowercase; at least two words each)\n" +
        "MODE: oneshot or monitor\n" +
        "INTERVAL: seconds between checks (monitor only; 10 to 300; default 30)\n" +
        "LANGUAGE: {LANG}\n" +
        "===CODE===\n" +
        "<the script>\n" +
        "===END===\n\n" +
        "RULES\n" +
        "- MODE oneshot (answers on demand): print the answer the user wants as short plain sentences or lines.\n" +
        "- MODE monitor (anything about watching, monitoring, tracking, keeping an eye, alerting): print exactly ONE line starting with 'STATUS: ' that sums up the current state as a natural spoken sentence " +
        "(for example 'STATUS: CPU 23 percent, memory 61 percent, disk C 74 percent full, battery 88 percent.') and one line 'ALERT: <spoken sentence>' for EACH problem right now. " +
        "Use the thresholds from the request; otherwise sensible defaults (CPU above 90 percent, memory above 90 percent, any disk above 90 percent full, battery below 15 percent while unplugged, unusually high temperature).\n" +
        "- READ-ONLY by default: never delete, modify, kill, install, download, upload or change anything unless the user explicitly asked for exactly that action.\n" +
        "- Output with Write-Output only (PowerShell) or print (python). No colours, no tables, no progress bars, no Write-Host.\n" +
        "- Wrap every probe in try/catch and use -ErrorAction SilentlyContinue so one missing sensor never breaks the script. Built-in cmdlets / standard library only, no modules, no internet unless the user asked for it.\n" +
        "- PowerShell 5.1 facts: use Get-CimInstance (never Get-WmiObject). CPU: (Get-CimInstance Win32_Processor | Measure-Object -Property LoadPercentage -Average).Average. " +
        "Memory: Get-CimInstance Win32_OperatingSystem (TotalVisibleMemorySize and FreePhysicalMemory are in KB). Disks: Get-CimInstance Win32_LogicalDisk -Filter 'DriveType=3'. " +
        "Battery: Get-CimInstance Win32_Battery (EstimatedChargeRemaining; BatteryStatus 1 means discharging). Uptime: (Get-Date) - (Get-CimInstance Win32_OperatingSystem).LastBootUpTime. " +
        "Top processes: Get-Process | Sort-Object CPU -Descending | Select-Object -First 3. Network: Get-NetAdapter, Test-Connection -Count 1 -Quiet.\n" +
        "- For a system monitor include CPU, memory, disks, battery (if present), uptime and the top process; keep the STATUS sentence short.\n";

    /** One call to the thinking model. Overridable for tests. */
    String forgeCall(String msgsJson) throws Exception {
        String content = completeDeep(msgsJson, 4500, 0.3);
        if (content == null || content.trim().isEmpty()) throw new Exception("the model returned nothing");
        return cleanComplex(content);
    }

    String forgeMsgs(String request, String prevCode, String error, String output) {
        String lang = isWin() ? "powershell" : "python (or sh for trivial tasks)";
        String os = isWin() ? "Windows (PowerShell 5.1)" : isMac() ? "macOS (python3 or sh)" : "Linux (python3 or sh)";
        String sys = FORGE_PROMPT.replace("{OS}", os).replace("{LANG}", lang);
        StringBuilder u = new StringBuilder("Skill request: ").append(request).append('\n');
        if (prevCode != null && !prevCode.isEmpty()) {
            u.append("\nYour previous script:\n").append(prevCode).append("\n\nIt failed or produced no usable output.\nERROR OUTPUT:\n")
             .append(error == null || error.isEmpty() ? "(none)" : (error.length() > 1500 ? error.substring(0, 1500) : error))
             .append("\nSTANDARD OUTPUT:\n").append(output == null || output.isEmpty() ? "(empty)" : (output.length() > 800 ? output.substring(0, 800) : output))
             .append("\n\nFix it and return the COMPLETE corrected answer in the same output format.");
        } else if (error != null && !error.isEmpty()) {
            u.append('\n').append(error);
        }
        return "{\"role\":\"system\",\"content\":" + js(sys) + "},{\"role\":\"user\",\"content\":" + js(u.toString()) + "}";
    }

    static String field(String head, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?im)^\\s*" + key + "\\s*:\\s*(.+)$").matcher(head);
        return m.find() ? m.group(1).trim() : "";
    }

    /** Parses the forge format into a spec map ("_code" holds the script). */
    Map<String, Object> parseForge(String raw) {
        if (raw == null) return null;
        String txt = raw.replace("\r", "");
        java.util.regex.Matcher cm = java.util.regex.Pattern.compile("(?is)===CODE===\\s*(.*?)\\s*(?:===END===|$)").matcher(txt);
        if (!cm.find()) return null;
        String code = cm.group(1).trim().replaceAll("(?s)^```[a-zA-Z0-9]*\\s*", "").replaceAll("(?s)\\s*```\\s*$", "").trim();
        if (code.length() < 20) return null;
        String head = txt.substring(0, cm.start());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", field(head, "NAME"));
        m.put("title", field(head, "TITLE"));
        m.put("description", field(head, "DESCRIPTION"));
        List<Object> trig = new ArrayList<>();
        for (String t : field(head, "TRIGGERS").split("\\|")) {
            String x = t.trim().toLowerCase(Locale.ROOT).replaceAll("^[\"'`]+|[\"'`]+$", "");
            if (x.length() >= 4) trig.add(x);
        }
        m.put("triggers", trig);
        m.put("mode", field(head, "MODE").toLowerCase(Locale.ROOT));
        m.put("interval", field(head, "INTERVAL"));
        m.put("language", field(head, "LANGUAGE").toLowerCase(Locale.ROOT));
        m.put("_code", code);
        return m;
    }

    @SuppressWarnings("unchecked")
    void normalizeSpec(Map<String, Object> sp, String request, String code) {
        String title = SkillStore.str(sp.get("title"));
        String name = SkillStore.clean(SkillStore.str(sp.get("name")));
        if (name.isEmpty()) name = SkillStore.clean(title);
        if (name.length() < 3) name = "skill_" + Integer.toHexString(request.hashCode() & 0xffff);
        if (title.isEmpty()) title = capWords(name.replace('_', ' '));
        sp.put("name", name);
        sp.put("title", title);
        if (SkillStore.str(sp.get("description")).isEmpty()) sp.put("description", title);
        String mode = SkillStore.str(sp.get("mode"));
        if (!mode.equals("monitor") && !mode.equals("oneshot")) mode = code.contains("STATUS:") ? "monitor" : "oneshot";
        sp.put("mode", mode);
        int iv = 30;
        try { iv = Integer.parseInt(SkillStore.str(sp.get("interval")).replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
        sp.put("interval", (long) Math.max(10, Math.min(300, iv)));
        String lang = SkillStore.str(sp.get("language"));
        if (isWin()) lang = "powershell";
        else if (!lang.equals("python") && !lang.equals("sh")) lang = lang.contains("sh") ? "sh" : "python";
        sp.put("language", lang);
        List<Object> trig = (List<Object>) sp.get("triggers");
        if (trig == null) { trig = new ArrayList<>(); sp.put("triggers", trig); }
        if (trig.size() < 2) { trig.add(title.toLowerCase(Locale.ROOT)); trig.add(name.replace('_', ' ')); }
        sp.put("request", request);
    }

    static final class RunRes { int exit = -1; String out = "", err = ""; boolean timedOut; }

    static Thread pump(final InputStream in, final StringBuilder sb) {
        Thread t = new Thread(() -> {
            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) if (sb.length() < 40000) sb.append(line).append('\n');
            } catch (Throwable ignored) {}
        }, "proton-skill-io");
        t.setDaemon(true);
        t.start();
        return t;
    }

    RunRes runScript(Map<String, Object> spec, int timeoutSec) {
        RunRes r = new RunRes();
        try {
            File sf = SkillStore.scriptFile(spec);
            String lang = SkillStore.str(spec.get("language"));
            List<String> cmd = new ArrayList<>();
            if (lang.equals("powershell"))
                cmd.addAll(Arrays.asList("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", sf.getAbsolutePath()));
            else if (lang.equals("python")) cmd.addAll(Arrays.asList(isWin() ? "python" : "python3", sf.getAbsolutePath()));
            else cmd.addAll(Arrays.asList("sh", sf.getAbsolutePath()));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(SkillStore.dir());
            final Process p = pb.start();
            try { p.getOutputStream().close(); } catch (Throwable ignored) {}
            StringBuilder so = new StringBuilder(), se = new StringBuilder();
            Thread t1 = pump(p.getInputStream(), so), t2 = pump(p.getErrorStream(), se);
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { r.timedOut = true; p.destroyForcibly(); }
            t1.join(1500); t2.join(1500);
            r.exit = r.timedOut ? -1 : p.exitValue();
            r.out = so.toString().trim();
            r.err = se.toString().trim();
        } catch (Throwable ex) { r.err = String.valueOf(ex.getMessage()); }
        return r;
    }

    static boolean scriptFailed(RunRes r, String mode) {
        if (r.timedOut || r.exit != 0) return true;
        if (r.err.contains("CategoryInfo") || r.err.contains("ParserError") || r.err.contains("FullyQualifiedErrorId")
                || r.err.contains("Traceback") || r.err.contains("SyntaxError")) return true;
        if (r.out.isEmpty()) return true;
        return mode.equals("monitor") && !r.out.contains("STATUS:");
    }

    static String describe(RunRes r) {
        if (r.timedOut) return "the script took longer than 25 seconds";
        String e = r.err.isEmpty() ? (r.out.isEmpty() ? "it printed nothing" : "unexpected output") : r.err;
        return e.length() > 400 ? e.substring(0, 400) : e;
    }

    /** Spoken form of a script's output (short outputs as-is, long ones summarised). */
    String speakable(String request, String out) {
        String flat = cleanSpoken(out.replaceAll("(?m)^\\s*(STATUS|ALERT):\\s*", "").replace('\n', ' '));
        if (flat.length() <= 260) return flat;
        try {
            String sys = "You are PROTON. A script just ran for the user's request. Turn its output into a short spoken answer: 1 to 3 sentences, plain words, "
                       + "say numbers naturally, no markdown, mention only what matters.";
            String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},{\"role\":\"user\",\"content\":"
                        + js("Request: " + request + "\n\nOUTPUT:\n" + (out.length() > 6000 ? out.substring(0, 6000) : out)) + "}";
            String c = completeFast(msgs, 350, 0.3);
            if (c != null && !c.trim().isEmpty()) return cleanSpoken(c);
        } catch (Throwable t) { log("skill summary failed: " + shortStr(String.valueOf(t.getMessage()))); }
        return flat.substring(0, 300);
    }

    /** STATUS sentence plus any ALERT sentences. */
    static String statusLine(String out) {
        String status = ""; StringBuilder alerts = new StringBuilder();
        for (String line : out.split("\\r?\\n")) {
            String t = line.trim();
            if (t.regionMatches(true, 0, "STATUS:", 0, 7)) status = t.substring(7).trim();
            else if (t.regionMatches(true, 0, "ALERT:", 0, 6)) alerts.append(' ').append(t.substring(6).trim());
        }
        String r = status;
        if (alerts.length() > 0) r = (r + " Warning:" + alerts).trim();
        return cleanSpoken(r);
    }

    /** Builds, tests (and repairs) a brand-new skill from the user's request. Returns what Proton says. */
    String createSkill(String request) throws Exception {
        log("skill forge: " + request);
        String raw = forgeCall(forgeMsgs(request, null, null, null));
        String code = "", lastErr = "", name = "";
        boolean saved = false, updated = false;
        Map<String, Object> sp = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            sp = parseForge(raw);
            if (sp == null) {
                raw = forgeCall(forgeMsgs(request, null, "Your last answer did not follow the required output format. Use the exact format.", null));
                continue;
            }
            code = (String) sp.remove("_code");
            normalizeSpec(sp, request, code);
            name = SkillStore.str(sp.get("name"));
            String[] risk = SkillStore.assess(code);
            if (risk[0].equals("block")) {
                if (saved) SkillStore.delete(name);
                log("skill blocked: " + risk[1]);
                return "I won't build that one. It would need something dangerous to your system, like " + shortStr(risk[1].replaceAll("[^A-Za-z0-9 \\-]", " ")) + ".";
            }
            Map<String, Object> old = SkillStore.get(name);
            updated = old != null;
            sp.put("created", old != null ? SkillStore.str(old.get("created")) : ProtonMemory.now());
            sp.put("version", old != null ? (long) ProtonMemory.n(old.get("version"), 1) + 1 : 1L);
            sp.put("runs", 0L);
            sp.put("risk", risk[0]);
            sp.put("riskReason", risk[1]);
            if (risk[0].equals("caution")) {       // never run unreviewed code that can change things
                sp.put("approved", false); sp.put("enabled", false);
                SkillStore.save(sp, code);
                pendingSkill = name;
                MemoryToast.show("Skill generated", SkillStore.str(sp.get("title")) + " \u00B7 waiting for your approval", 2);
                openApprovalFor(sp, code);
                return "I built " + SkillStore.str(sp.get("title")) + ", but it can change things or reach the internet, so I haven't run it. "
                     + "Attention: I've opened an approval window. Click approve to enable it, or deny to discard it.";
            }
            sp.put("approved", true); sp.put("enabled", true);
            SkillStore.save(sp, code);
            saved = true;
            RunRes rr = runScript(sp, 25);
            String mode = SkillStore.str(sp.get("mode"));
            if (!scriptFailed(rr, mode)) {
                SkillStore.touch(name);
                String title = SkillStore.str(sp.get("title"));
                MemoryToast.show(updated ? "Skill updated" : "Skill generated", title + " \u00B7 ready to use", 2);
                if (mode.equals("monitor")) {
                    String st = statusLine(rr.out);
                    skillStatus.put(name, st); skillStatusAt.put(name, System.currentTimeMillis());
                    startMonitor(SkillStore.get(name));
                    return "Skill ready: " + title + ". I'm watching it in the background and I'll speak up if anything looks wrong. Right now: " + st;
                }
                return "Skill ready: " + title + ". " + speakable(request, rr.out);
            }
            lastErr = describe(rr);
            log("skill test failed (attempt " + (attempt + 1) + "): " + lastErr);
            if (attempt < 2) raw = forgeCall(forgeMsgs(request, code, rr.err.isEmpty() ? lastErr : rr.err, rr.out));
        }
        if (saved && !name.isEmpty() && !updated) SkillStore.delete(name);
        return "I tried three times, but I couldn't get that skill to run cleanly: " + shortStr(lastErr.replace('\n', ' ')) + ".";
    }

    String createSkillReply(String request) {
        try { return createSkill(request); }
        catch (Throwable t) {
            log("skill forge error: " + t);
            return "I couldn't build that skill right now. " + shortStr(String.valueOf(t.getMessage()));
        }
    }

    /* ---------- monitors ---------- */
    void startMonitor(final Map<String, Object> spec) {
        if (spec == null) return;
        final String name = SkillStore.str(spec.get("name"));
        stopMonitor(name);
        long iv = Math.max(10, Math.min(600, (long) ProtonMemory.n(spec.get("interval"), 30)));
        monitors.put(name, skillPool.scheduleWithFixedDelay(() -> monitorTick(name), iv, iv, TimeUnit.SECONDS));
        log("monitor started: " + name + " every " + iv + "s");
    }

    void stopMonitor(String name) {
        java.util.concurrent.ScheduledFuture<?> f = monitors.remove(name);
        if (f != null) f.cancel(false);
    }

    void monitorTick(String name) {
        try {
            Map<String, Object> sp = SkillStore.get(name);
            if (sp == null || !SkillStore.truthy(sp.get("enabled")) || !SkillStore.truthy(sp.get("approved"))) { stopMonitor(name); return; }
            RunRes rr = runScript(sp, 25);
            SkillStore.touch(name);
            long now = System.currentTimeMillis();
            String status = "";
            List<String> alerts = new ArrayList<>();
            for (String line : rr.out.split("\\r?\\n")) {
                String t = line.trim();
                if (t.regionMatches(true, 0, "STATUS:", 0, 7)) status = t.substring(7).trim();
                else if (t.regionMatches(true, 0, "ALERT:", 0, 6)) alerts.add(t.substring(6).trim());
            }
            if (!status.isEmpty()) { skillStatus.put(name, cleanSpoken(status)); skillStatusAt.put(name, now); }
            for (String a : alerts) {
                String k = name + "|" + a.replaceAll("[0-9.]+", "#");
                Long seen = alertSeen.get(k);
                if (seen != null && now - seen < 15 * 60 * 1000L) continue;
                alertSeen.put(k, now);
                java.util.function.Consumer<String> sp2 = alertSpeaker;
                if (sp2 != null) sp2.accept(cleanSpoken(a));
            }
        } catch (Throwable t) { log("monitor " + name + " failed: " + shortStr(String.valueOf(t.getMessage()))); }
    }

    void startSkillRuntime() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(2500);
                for (Map<String, Object> sp : SkillStore.list())
                    if ("monitor".equals(SkillStore.str(sp.get("mode"))) && SkillStore.truthy(sp.get("enabled")) && SkillStore.truthy(sp.get("approved")))
                        startMonitor(sp);
            } catch (Throwable ignored) {}
        }, "proton-skill-boot");
        t.setDaemon(true);
        t.start();
    }

    /* ---------- using skills ---------- */

    /** Runs an installed skill for a spoken request; repairs it once if it broke. */
    String runSkill(Map<String, Object> sp, String userText) {
        String name = SkillStore.str(sp.get("name")), title = SkillStore.str(sp.get("title"));
        if (!SkillStore.truthy(sp.get("approved"))) {
            openApprovalFor(sp, null);
            return title + " is waiting for your approval. I've opened the approval window.";
        }
        String mode = SkillStore.str(sp.get("mode"));
        long iv = (long) ProtonMemory.n(sp.get("interval"), 30);
        if (mode.equals("monitor") && monitors.containsKey(name)) {
            Long at = skillStatusAt.get(name);
            String st = skillStatus.get(name);
            if (st != null && at != null && System.currentTimeMillis() - at < (iv * 2 + 5) * 1000L) return st;
        }
        RunRes rr = runScript(sp, 25);
        if (scriptFailed(rr, mode)) {
            String healed = healSkill(sp, userText, rr);
            if (healed != null) return healed;
            return "The " + title + " skill hit an error: " + shortStr(describe(rr).replace('\n', ' ')) + ".";
        }
        SkillStore.touch(name);
        if (mode.equals("monitor")) {
            String st = statusLine(rr.out);
            skillStatus.put(name, st); skillStatusAt.put(name, System.currentTimeMillis());
            return monitors.containsKey(name) ? st : st + " Monitoring is currently paused.";
        }
        return speakable(userText, rr.out);
    }

    /** A saved skill broke (an update, a missing sensor...): rewrite it once and run it again. */
    String healSkill(Map<String, Object> sp, String userText, RunRes failed) {
        try {
            String name = SkillStore.str(sp.get("name"));
            String request = SkillStore.str(sp.get("request"));
            String raw = forgeCall(forgeMsgs(request.isEmpty() ? userText : request, SkillStore.code(sp),
                                             failed.err.isEmpty() ? describe(failed) : failed.err, failed.out));
            Map<String, Object> n = parseForge(raw);
            if (n == null) return null;
            String code = (String) n.remove("_code");
            String[] risk = SkillStore.assess(code);
            if (!risk[0].equals("safe")) return null;
            normalizeSpec(n, request.isEmpty() ? userText : request, code);
            n.put("name", name);
            n.put("created", SkillStore.str(sp.get("created")));
            n.put("version", (long) ProtonMemory.n(sp.get("version"), 1) + 1);
            n.put("runs", sp.get("runs") == null ? 0L : sp.get("runs"));
            n.put("risk", "safe"); n.put("riskReason", "");
            n.put("approved", true); n.put("enabled", sp.get("enabled") == null ? Boolean.TRUE : sp.get("enabled"));
            SkillStore.save(n, code);
            RunRes rr = runScript(n, 25);
            if (scriptFailed(rr, SkillStore.str(n.get("mode")))) return null;
            MemoryToast.show("Skill updated", SkillStore.str(n.get("title")) + " \u00B7 repaired itself", 2);
            if (SkillStore.str(n.get("mode")).equals("monitor")) {
                String st = statusLine(rr.out);
                skillStatus.put(name, st); skillStatusAt.put(name, System.currentTimeMillis());
                if (SkillStore.truthy(n.get("enabled"))) startMonitor(SkillStore.get(name));
                return "I repaired that skill. " + st;
            }
            return "I repaired that skill. " + speakable(userText, rr.out);
        } catch (Throwable t) { log("heal failed: " + shortStr(String.valueOf(t.getMessage()))); return null; }
    }

    /** Opens the red / black approval window for a skill that is waiting for permission. */
    void openApprovalFor(final Map<String, Object> spec, String codeOrNull) {
        final String name = SkillStore.str(spec.get("name")), title = SkillStore.str(spec.get("title"));
        String code = codeOrNull != null ? codeOrNull : SkillStore.code(spec);
        pendingSkill = name;
        ApprovalDialog.show(name, title, SkillStore.str(spec.get("description")), SkillStore.riskReasons(code), code,
            () -> new Thread(() -> {
                Map<String, Object> fresh = SkillStore.get(name);
                String r = fresh == null ? "That skill no longer exists." : approveSkill(fresh);
                java.util.function.Consumer<String> sp2 = sayAloud;
                if (sp2 != null) sp2.accept(r);
            }, "proton-approve").start(),
            () -> new Thread(() -> {
                stopMonitor(name);
                SkillStore.delete(name);
                if (name.equals(pendingSkill)) pendingSkill = "";
                MemoryToast.show("Skill discarded", title + " \u00B7 denied and removed", 2);
                java.util.function.Consumer<String> sp2 = sayAloud;
                if (sp2 != null) sp2.accept("Understood. I've discarded that skill.");
            }, "proton-deny").start());
    }

    String approveSkill(Map<String, Object> sp) {
        String name = SkillStore.str(sp.get("name")), title = SkillStore.str(sp.get("title"));
        ApprovalDialog.close(name);
        SkillStore.update(name, m -> { m.put("approved", true); m.put("enabled", true); });
        Map<String, Object> fresh = SkillStore.get(name);
        if (name.equals(pendingSkill)) pendingSkill = "";
        MemoryToast.show("Skill approved", title + " \u00B7 enabled", 2);
        String r = fresh == null ? "" : runSkill(fresh, title);
        if (fresh != null && "monitor".equals(SkillStore.str(fresh.get("mode")))) startMonitor(fresh);
        return "Approved. " + title + " is enabled. " + r;
    }

    static final java.util.regex.Pattern APPROVE_RX = java.util.regex.Pattern.compile(
        "^(?:yes |ok |okay |please |sure |go ahead and )*(?:approve|allow|authori[sz]e|enable|activate)(?: the)?(?: skill)?(?: (.+))?$");

    /** Everything about skills: building them, managing them, and triggering them by voice. Null = not a skill request. */
    String trySkills(String userText) {
        if (userText == null) return null;
        String raw = userText.trim();
        String n = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9' ]", " ").replaceAll("\\s+", " ").trim();
        if (n.length() < 4) return null;
        List<Map<String, Object>> all = SkillStore.list();

        // ---- management ----
        if (n.matches(".*\\b(?:what|which|list|show)\\b.*\\b(?:skills|abilities)\\b.*") && !SKILL_CREATE_RX.matcher(raw).find()) {
            if (all.isEmpty()) return "I haven't developed any extra skills yet. Ask me to build one, for example a skill that monitors your system.";
            StringBuilder b = new StringBuilder("I have " + all.size() + (all.size() == 1 ? " skill: " : " skills: "));
            for (int i = 0; i < all.size(); i++) {
                if (i > 0) b.append(i == all.size() - 1 ? " and " : ", ");
                b.append(SkillStore.str(all.get(i).get("title")));
            }
            return b.append('.').toString();
        }
        if (!all.isEmpty() && n.matches(".*\\b(?:delete|remove|uninstall|erase|get rid of)\\b.*\\bskills?\\b.*")) {
            Map<String, Object> t = SkillStore.byWords(n.replaceAll("\\b(?:delete|remove|uninstall|erase|get rid of)\\b", " "));
            if (t == null) return null;
            String name = SkillStore.str(t.get("name"));
            stopMonitor(name);
            SkillStore.delete(name);
            return "Done. The " + SkillStore.str(t.get("title")) + " skill has been removed.";
        }
        boolean anyMonitor = false;
        for (Map<String, Object> sp : all) if ("monitor".equals(SkillStore.str(sp.get("mode")))) anyMonitor = true;
        if (anyMonitor && n.matches("^(?:please )?(?:stop|pause|disable|cancel|turn off|end)\\b.*\\b(?:monitoring|monitor|watching)\\b.*")) {
            Map<String, Object> t = SkillStore.byWords(n);
            int c = 0;
            for (Map<String, Object> sp : all) {
                if (!"monitor".equals(SkillStore.str(sp.get("mode")))) continue;
                if (t != null && !SkillStore.str(t.get("name")).equals(SkillStore.str(sp.get("name")))) continue;
                String nm = SkillStore.str(sp.get("name"));
                stopMonitor(nm);
                SkillStore.update(nm, m -> m.put("enabled", false));
                c++;
            }
            return c > 0 ? "Monitoring paused. Say start monitoring whenever you want it back." : null;
        }
        if (anyMonitor && n.matches("^(?:please )?(?:start|resume|restart|turn on|enable)\\b.*\\b(?:monitoring|monitor|watching)\\b.*")) {
            Map<String, Object> t = SkillStore.byWords(n);
            int c = 0;
            for (Map<String, Object> sp : all) {
                if (!"monitor".equals(SkillStore.str(sp.get("mode"))) || !SkillStore.truthy(sp.get("approved"))) continue;
                if (t != null && !SkillStore.str(t.get("name")).equals(SkillStore.str(sp.get("name")))) continue;
                String nm = SkillStore.str(sp.get("name"));
                SkillStore.update(nm, m -> m.put("enabled", true));
                startMonitor(SkillStore.get(nm));
                c++;
            }
            return c > 0 ? "Monitoring resumed." : null;
        }
        java.util.regex.Matcher am = APPROVE_RX.matcher(n);
        if (am.find() && !all.isEmpty()) {
            String arg = am.group(1) == null ? "" : am.group(1).trim();
            Map<String, Object> t = arg.isEmpty() ? null : SkillStore.byWords(arg);
            if (t == null && (arg.isEmpty() || arg.matches("it|that|this|the skill|skill|that skill|this skill")) && !pendingSkill.isEmpty())
                t = SkillStore.get(pendingSkill);
            if (t != null && !SkillStore.truthy(t.get("approved"))) {
                startEarlySpeech(pick("Approved. Running it now.", "Understood. Enabling it."));
                return approveSkill(t);
            }
        }

        // ---- build a new skill ----
        if (SKILL_CREATE_RX.matcher(raw).find()) {
            startEarlySpeech(pick("Understood. Developing that skill now.", "Give me a moment. I'll build that ability.", "On it. Forging a new skill."));
            return createSkillReply(raw);
        }

        // ---- use an installed skill ----
        if (!all.isEmpty()) {
            Map<String, Object> m = SkillStore.match(raw);
            if (m != null) return runSkill(m, raw);
        }
        return null;
    }

    String runSkillByName(String target) {
        Map<String, Object> sp = SkillStore.get(target == null ? "" : target);
        if (sp == null) sp = SkillStore.byWords(target == null ? "" : target);
        return sp == null ? "I don't have a skill called " + target + "." : runSkill(sp, target);
    }

    /* ============================================================
     * SPEAK THE ACKNOWLEDGEMENT NOW, DO THE WORK WHILE TALKING
     * ============================================================ */
    volatile java.util.function.Consumer<String> earlySpeaker;
    private volatile Thread earlyThread;
    private volatile String earlyText;
    private volatile String followUp;

    void startEarlySpeech(final String text) {
        java.util.function.Consumer<String> sp = earlySpeaker;
        if (sp == null || text == null || text.trim().isEmpty()) return;
        earlyText = text.trim();
        Thread t = new Thread(() -> { try { sp.accept(text.trim()); } catch (Throwable ignored) {} }, "proton-early-speech");
        t.setDaemon(true);
        earlyThread = t;
        t.start();
    }

    /** The UI calls this once process() returned: what is still left to say aloud (null = nothing). */
    String remainingSpeech(String reply) {
        Thread t = earlyThread;
        if (t == null) return reply;
        try { t.join(40000); } catch (InterruptedException ignored) {}
        String fu = followUp;
        earlyThread = null; earlyText = null; followUp = null;
        return fu;
    }

    /** Remembers what still has to be said after the early acknowledgement. */
    String closeWith(String reply) {
        String et = earlyText;
        if (et != null && reply != null) {
            String fu = reply.startsWith(et) ? reply.substring(et.length()).trim() : reply;
            followUp = fu.isEmpty() ? null : fu;
        }
        return reply;
    }

    /* ============================================================
     * JARVIS LAYER: instant answers, personality, memory of the user
     * ============================================================ */
    static String pick(String... a) { return a[java.util.concurrent.ThreadLocalRandom.current().nextInt(a.length)]; }

    static String secondPerson(String s) {
        String t = " " + s + " ";
        t = t.replaceAll("(?i)\\bi am\\b", "you are").replaceAll("(?i)\\bi'm\\b", "you're").replaceAll("(?i)\\bi've\\b", "you've")
             .replaceAll("(?i)\\bmyself\\b", "yourself").replaceAll("(?i)\\bmy\\b", "your").replaceAll("(?i)\\bme\\b", "you")
             .replaceAll("(?i)\\bi\\b", "you");
        t = t.trim();
        return t.isEmpty() ? t : Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }

    static String capWords(String s) {
        StringBuilder b = new StringBuilder();
        for (String w : s.trim().split("\\s+")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase(Locale.ROOT));
        }
        return b.toString();
    }

    static final java.util.regex.Pattern NAME_RX = java.util.regex.Pattern.compile(
        "(?i)^(?:please |ok |okay )?(?:proton[, ]+)?(?:my name is|my name's|call me|you can call me|i am called|i'm called)\\s+([\\p{L}][\\p{L}'\\- ]{0,24}?)\\s*[.!]?$");
    static final java.util.regex.Pattern REMEMBER_RX = java.util.regex.Pattern.compile(
        "(?i)^(?:please |ok |okay )?(?:proton[, ]+)?remember (?:that )?(.{3,200}?)\\s*[.!]?$");
    static final java.util.regex.Pattern FORGET_RX = java.util.regex.Pattern.compile(
        "(?i)^(?:please |ok |okay )?(?:proton[, ]+)?forget (?:that |about |what i said about )?(.{2,100}?)\\s*[.!]?$");
    static final Set<String> NOT_NAMES = new HashSet<>(Arrays.asList(
        "back", "later", "maybe", "tomorrow", "tonight", "when", "if", "please", "now", "soon", "again", "anything", "whatever"));

    /** Zero-network answers. Returns null when the request needs the real brain. */
    String tryInstant(String userText) {
        if (userText == null) return null;
        String raw = userText.trim().replaceAll("\\s+", " ");
        if (raw.isEmpty()) return null;
        String n = raw.toLowerCase(Locale.ROOT).replaceAll("[.!?]+$", "").trim()
                      .replaceFirst("^(?:please |ok |okay )+", "").replaceFirst("^proton[, ]+(?=\\S)", "").trim();
        if (n.isEmpty()) return null;
        String who = UserFacts.name();
        String call = who.isEmpty() ? "" : ", " + who;
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        java.util.regex.Matcher m;

        // ---- things about the user ----
        m = NAME_RX.matcher(raw);
        if (m.find()) {
            String nm = m.group(1).trim();
            boolean filler = false;
            for (String w : nm.toLowerCase(Locale.ROOT).split("\\s+")) if (NOT_NAMES.contains(w)) filler = true;
            if (!filler && nm.split("\\s+").length <= 3) {
                nm = capWords(nm);
                UserFacts.setName(nm);
                return pick("Pleasure to meet you, " + nm + ". I'll remember that.",
                            "Understood, " + nm + ". I'll call you that from now on.");
            }
        }
        if (n.matches("what('s| is) my name|who am i|do you know my name|what do you call me")) {
            return who.isEmpty() ? "I don't know your name yet. Just say, my name is, and then your name."
                                 : "You're " + who + ".";
        }
        m = REMEMBER_RX.matcher(raw);
        if (m.find()) {
            UserFacts.addFact(m.group(1).trim());
            return pick("Noted. I'll remember that" + call + ".", "Got it. That's stored.", "Understood. I won't forget.");
        }
        m = FORGET_RX.matcher(raw);
        if (m.find() && !m.group(1).trim().toLowerCase(Locale.ROOT).matches("it|that|this|about it|about that|everything i said|the last thing")) {
            int gone = UserFacts.forget(m.group(1));
            return gone > 0 ? "Done. It's forgotten." : "I don't have anything stored like that.";
        }
        if (n.matches("what do you (know|remember) about me|what have i told you|what do you remember( about me)?")) {
            List<String> f = UserFacts.facts();
            if (who.isEmpty() && f.isEmpty()) return "Nothing yet. Tell me about yourself and say remember that, and I'll keep it.";
            StringBuilder b = new StringBuilder();
            if (!who.isEmpty()) b.append("Your name is ").append(who).append(". ");
            for (int i = 0; i < Math.min(5, f.size()); i++) b.append(secondPerson(f.get(i).replaceAll("[.!]+$", ""))).append(". ");
            return b.toString().trim();
        }

        // ---- time and date ----
        if (n.length() < 48 && n.matches(".*\\b(what time is it|what'?s the time|what is the time|current time|tell me the time|time right now|time now)\\b.*"))
            return "It's " + now.format(java.time.format.DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)) + ".";
        if (n.length() < 48 && n.matches(".*\\b(what'?s (the )?date|what is (the )?date|today'?s date|what day is it|what is today|what'?s today|which day is it|current date)\\b.*"))
            return "Today is " + now.format(java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.ENGLISH)) + ".";

        // ---- small talk (instant) ----
        if (n.matches("(hello|hi|hey|yo|hey there|hello there|hi there|proton|hey proton|hello proton|hi proton)")) {
            int h = now.getHour();
            String part = h < 12 ? "Good morning" : h < 17 ? "Good afternoon" : "Good evening";
            return pick(part + call + ". How may I help?", "At your service" + call + ".", "Hello" + call + ". What do you need?");
        }
        m = java.util.regex.Pattern.compile("good (morning|afternoon|evening|night)( proton)?").matcher(n);
        if (m.matches()) {
            if (m.group(1).equals("night")) return "Good night" + call + ". Rest well.";
            return "Good " + m.group(1) + call + ". " + pick("What can I do for you?", "Ready when you are.", "How may I help?");
        }
        if (n.matches("how are you( doing)?( today)?|how'?s it going|how are things|how do you feel"))
            return pick("All systems running smoothly" + call + ". What can I do for you?",
                        "Running at full capacity and ready to help.", "Sharp as ever. What do you need?");
        if (n.matches("(thanks|thank you|thank you so much|thanks a lot|cheers|much appreciated|thank you proton|thanks proton)"))
            return pick("Always a pleasure" + call + ".", "Anytime.", "Happy to help.");
        if (n.matches("who are you|what are you|what is your name|what'?s your name|introduce yourself|tell me about yourself"))
            return "I'm Proton, your personal AI. I can operate your PC, see your screen, search the live web and answer almost anything. Just ask.";
        if (n.matches("what can you do|what are your (abilities|capabilities|features)|what do you do"))
            return "I can open and operate apps with the mouse and keyboard, write code and documents, build presentations, look at your screen, search the live web, control your volume and windows, and answer questions. Try asking me to create a presentation.";

        // ---- exact arithmetic ----
        String mathAns = tryMath(n);
        if (mathAns != null) return mathAns;
        return null;
    }

    /* ---------- arithmetic ---------- */
    static String tryMath(String n) {
        String s = n.replaceFirst("^(?:what is|what's|whats|calculate|compute|solve|how much is|work out|evaluate|tell me|what does|what do)\\s+(?:the\\s+)?", "").trim();
        s = s.replaceFirst("\\s+(?:equal|equals|is)$", "");
        s = s.replaceAll("(\\d),(\\d{3})", "$1$2");
        s = s.replaceAll("square root of ([0-9.]+)", "sqrt($1)");
        s = s.replaceAll("([0-9.]+)\\s*(?:%|percent)\\s+of\\s+([0-9.]+)", "($1/100*$2)");
        s = s.replaceAll("([0-9.]+) squared", "($1^2)").replaceAll("([0-9.]+) cubed", "($1^3)");
        s = s.replaceAll("\\bplus\\b", "+").replaceAll("\\bminus\\b", "-")
             .replaceAll("\\b(?:times|multiplied by|into)\\b", "*").replaceAll("(?<=[0-9)])\\s*x\\s*(?=[0-9(])", "*")
             .replaceAll("\\b(?:divided by|over)\\b", "/").replaceAll("\\bto the power (?:of )?", "^")
             .replaceAll("\\bmod(?:ulo)?\\b", "%").replace("\u00D7", "*").replace("\u00F7", "/");
        String c = s.replaceAll("\\s+", "");
        if (c.length() < 3 || !c.matches("(?:sqrt|[0-9.+\\-*/^%()])+")) return null;
        if (!c.matches(".*[0-9].*") || !c.matches(".*(?:[+\\-*/^%]|sqrt).*")) return null;
        Double v = evalMath(c);
        if (v == null) return null;
        String out = fmtNum(v);
        return pick("It comes to " + out + ".", "That's " + out + ".", "The answer is " + out + ".");
    }

    static String fmtNum(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-9 && Math.abs(v) < 1e15) return String.valueOf((long) Math.rint(v));
        return new java.math.BigDecimal(v).setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    static Double evalMath(String s) {
        try {
            MathP p = new MathP(s);
            double v = p.expr();
            if (p.pos != p.s.length() || Double.isNaN(v) || Double.isInfinite(v)) return null;
            return v;
        } catch (RuntimeException e) { return null; }
    }

    static final class MathP {
        final String s; int pos = 0;
        MathP(String in) { s = in; }
        double expr() {
            double v = term();
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == '+') { pos++; v += term(); } else if (c == '-') { pos++; v -= term(); } else break;
            }
            return v;
        }
        double term() {
            double v = pow();
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == '*') { pos++; v *= pow(); }
                else if (c == '/') { pos++; double d = pow(); if (d == 0) throw new ArithmeticException(); v /= d; }
                else if (c == '%') { pos++; double d = pow(); if (d == 0) throw new ArithmeticException(); v %= d; }
                else break;
            }
            return v;
        }
        double pow() {
            double b = unary();
            if (pos < s.length() && s.charAt(pos) == '^') { pos++; return Math.pow(b, pow()); }
            return b;
        }
        double unary() {
            if (pos < s.length() && s.charAt(pos) == '-') { pos++; return -unary(); }
            if (pos < s.length() && s.charAt(pos) == '+') { pos++; return unary(); }
            return atom();
        }
        double atom() {
            if (s.startsWith("sqrt", pos)) {
                pos += 4;
                double v = atom();
                if (v < 0) throw new ArithmeticException();
                return Math.sqrt(v);
            }
            if (pos < s.length() && s.charAt(pos) == '(') {
                pos++;
                double v = expr();
                if (pos >= s.length() || s.charAt(pos) != ')') throw new IllegalStateException();
                pos++;
                return v;
            }
            int st = pos;
            while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
            if (st == pos) throw new IllegalStateException();
            return Double.parseDouble(s.substring(st, pos));
        }
    }

    /* ---------- conversation (real answers, not 35-word JSON) ---------- */
    static final java.util.regex.Pattern CHAT_RX = java.util.regex.Pattern.compile(
        "^(?:please )?(?:hey |ok |okay )?(?:proton[, ]+)?(?:what|what's|whats|who|who's|why|how|when|where|which|explain|tell me|describe|define|compare|"
      + "difference between|calculate|solve|translate|summari[sz]e|teach me|give me (?:a|an|some|the)|can you (?:explain|tell|help me understand)|"
      + "could you (?:explain|tell)|is it|is there|are there|are you|do you|does it|did |should i|recommend|suggest|what do you think|"
      + "joke|riddle|motivate|brainstorm|write (?:me )?(?:a|an) (?:poem|story|joke|haiku|limerick)|i want to (?:know|understand|learn)|i wonder|"
      + "help me understand|why is|why does|what would|imagine)\\b");

    boolean isChatLike(String t) {
        if (t == null) return false;
        String n = t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 4) return false;
        if (DESKTOP_CMD_RX.matcher(n).find()) return false;
        return CHAT_RX.matcher(n).find();
    }

    static final String PERSONA =
        "You are PROTON, a JARVIS-style AI companion living on the user's PC. Your reply is SPOKEN ALOUD.\n" +
        "- Answer directly and correctly FIRST, with substance: real facts, clear reasoning, concrete numbers and examples.\n" +
        "- Voice: calm, sharp, quietly witty, loyal. Never robotic. Never say 'as an AI' or 'I'm just a language model'.\n" +
        "- Length: 1 to 4 sentences (under about 70 words) for simple questions; up to about 160 words when asked to explain, compare, teach or tell a story.\n" +
        "- Plain spoken English only: no markdown, no lists, no emojis, no URLs. Say numbers and symbols the way a person speaks.\n" +
        "- If you are not sure, say so in a few words instead of guessing. Never invent facts, quotes or statistics.\n" +
        "- You may end with one short, relevant offer or follow-up when it is genuinely useful, but not every time.\n" +
        "- If the user is really asking you to DO something on the computer (open, click, type, write into an app, play, close, change a setting, search the web), reply with exactly [[ACTION]] and nothing else.\n";

    static final java.util.regex.Pattern HARD_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(prove|proof|derive|derivation|analy[sz]e|analysis|optimi[sz]e|algorithm|complexity|big o|step by step|puzzle|riddle|paradox|"
      + "logic|logical|probability|statistics|equation|integral|derivative|matrix|theorem|calculus|debug|design a|architecture|"
      + "trade-?offs?|pros and cons|deduce|infer|estimate|forecast)\\b");

    /** How hard should the model think? Hard problems get full reasoning; quick facts stay fast. */
    static String effortFor(String t) {
        if (t == null) return "medium";
        int words = t.trim().split("\\s+").length;
        if (HARD_RX.matcher(t).find() || words >= 28) return "high";
        return (words <= 7 && t.trim().toLowerCase(Locale.ROOT).matches("^(?:what|what's|who|who's|when|where|which|define)\\b.*")) ? "low" : "medium";
    }

    /** Thoughtful answer path for questions and conversation. Returns null when it is really a PC command. */
    String converse(String userText) throws Exception {
        boolean complex = isComplexTask(userText);
        String sys = (complex ? REASONING_PERSONA : PERSONA) + "\nCONTEXT\n- NOW: " + java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, h:mm a", Locale.ENGLISH)) + "\n"
                + UserFacts.promptBlock();
        StringBuilder msgs = new StringBuilder();
        msgs.append("{\"role\":\"system\",\"content\":").append(js(sys)).append("}");
        synchronized (history) {
            for (ChatMsg m : history) {
                if (m.role.equals("user") && m.content.equals(userText)) continue;   // the current turn is appended below
                msgs.append(",{\"role\":\"").append(m.role).append("\",\"content\":").append(js(m.content)).append("}");
            }
        }
        msgs.append(",{\"role\":\"user\",\"content\":").append(js(userText)).append("}");
        String effort = effortFor(userText);
        String out;
        if (complex) {
            out = cleanComplex(streamDeep(msgs.toString(), effort.equals("high") ? 4096 : 2600, 0.6));
        } else {
            String raw = completeFast(msgs.toString(), effort.equals("high") ? 2200 : 900,
                    effort.equals("high") ? 0.4 : 0.6);
            if (raw == null) return null;
            out = cleanSpoken(raw);
        }
        if (out.contains("[[WEB]]")) return "[[WEB]]";
        if (out.isEmpty() || out.contains("[[ACTION]]")) return null;
        return out;
    }

    /** Reflex results are log-style ("opening Notepad"); turn them into something a person would say. */
    static String jarvisReflex(String r) {
        if (r == null) return null;
        String t = r.replaceFirst("^\\W*Reflex:\\s*", "").trim();
        if (t.isEmpty()) return "Done.";
        String l = t.toLowerCase(Locale.ROOT);
        if (l.startsWith("failed")) {
            String d = t.replaceFirst("(?i)^failed:?\\s*", "").trim();
            return "I couldn't do that" + (d.isEmpty() ? "." : ": " + shortStr(d).replaceAll("[.]+$", "") + ".");
        }
        if (l.startsWith("already open")) return "That's already open, so I've brought it to the front.";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)^opening\\s+(.+?)[.\\s]*$").matcher(t);
        if (m.find()) return pick("Right away. ", "On it. ", "Certainly. ", "") + "Opening " + m.group(1) + ".";
        if (t.matches("(?s)^[a-z ]+ \".*\"$")) return pick("Typed it.", "Done.", "There you go.");
        String out = Character.toUpperCase(t.charAt(0)) + t.substring(1);
        if (!out.matches("(?s).*[.!?\"]$")) out += ".";
        return out;
    }

    /* ---------- failures: be honest and try to fix them ---------- */
    final List<String> stepFailures = new ArrayList<>();
    volatile boolean healable = false, planHasGui = false, inHeal = false;

    void noteFailure(Step st, String res) {
        if (res == null || !res.startsWith("failed")) return;
        stepFailures.add(st.action + " " + st.target + ": " + res.replaceFirst("(?i)^failed:?\\s*", ""));
        String a = st.action == null ? "" : st.action;
        if (a.equals("findclick") || a.equals("finddoubleclick") || a.equals("findmove")) healable = true;
    }

    String finishPlan(Plan p, String userText) {
        try {
            if (healable && !planHasGui && !inHeal && isWin() && !stepFailures.isEmpty()) {
                inHeal = true;
                try {
                    log("self-heal: a mouse step failed -> handing over to the GUI agent");
                    String r = doGui("Complete this request on screen: " + userText
                                     + ". An earlier attempt failed at: " + stepFailures.get(0));
                    p.speech = guiSpeech(r, p.speech);
                    if (r != null && r.startsWith("done:")) stepFailures.clear();
                } catch (Throwable t) { log("self-heal failed: " + shortStr(String.valueOf(t.getMessage()))); }
                finally { inHeal = false; }
            }
        } catch (Throwable ignored) {}
        String reply = p.speech == null ? "" : p.speech;
        if (!stepFailures.isEmpty()) {
            String f = shortStr(stepFailures.get(0).replaceFirst("^[a-z]+ ", ""));
            reply = (reply + " One thing didn't go through: " + f.replaceAll("[.]+$", "") + ".").trim();
        }
        remember("assistant", reply);
        return closeWith(reply);
    }

    String chat(String userText) throws Exception {
        String sys = SYSTEM_PROMPT + sessionSnapshot() + "\n==========================================\n";
        StringBuilder msgs = new StringBuilder();
        msgs.append("{\"role\":\"system\",\"content\":").append(js(sys)).append("}");
        synchronized (history) {
            for (ChatMsg m : history)
                msgs.append(",{\"role\":\"").append(m.role)
                    .append("\",\"content\":").append(js(m.content)).append("}");
        }
        msgs.append(",{\"role\":\"user\",\"content\":").append(js(userText)).append("}");
        String content;
        int words = userText == null ? 0 : userText.trim().split("\\s+").length;
        if (isComplexTask(userText)) {
            content = streamDeep(msgs.toString(), 4096, 0.3);
        } else {
            content = completeFast(msgs.toString(), words >= 22 ? 1400 : 900, 0.3);
        }
        if (content == null || content.trim().isEmpty()) throw new Exception("empty model reply");
        return content;
    }

    static final String SYSTEM_PROMPT =
        "You are PROTON, a persistent voice assistant that controls the user's PC with\n" +
        "keyboard, mouse, vision (screenshot analysis) and window management.\n" +
        "Your reply is spoken aloud to the user, so talk naturally and conversationally.\n" +
        "You REMEMBER the current session. Follow-up commands refer to the previous turn.\n" +
        "Reply with ONLY one JSON object. No markdown. No explanation.\n\n" +
        "PERSONALITY (JARVIS)\n" +
        "- Calm, sharp, quietly witty and loyal. Competent first, charming second. Never robotic, never say 'as an AI'.\n" +
        "- Acknowledge actions in 3-12 natural words and vary them ('Right away.', 'On it.', 'Consider it done.', 'Opening that now.').\n" +
        "- If the user's name is in the session block you may use it now and then.\n" +
        "- If a request is ambiguous, pick the most sensible reading, act, and say what you assumed in one clause.\n" +
        "- Choose the shortest RELIABLE plan: one gui step for multi-click app tasks, hotkeys when they are dependable, no pointless extra steps.\n" +
        "- For questions and chat give a real, correct, helpful answer in speech (up to about 80 words) with steps []. Be honest when unsure.\n\n" +
        "Preferred format:\n" +
        "{\"speech\":\"<short reply>\",\"steps\":[{\"action\":\"...\",\"target\":\"...\",\"wait\":2000}, ...]}\n\n" +
        "SESSION MEMORY RULES (VERY IMPORTANT)\n" +
        "- The CURRENT SESSION block below tells you the last app opened, last window focused,\n" +
        "  and what content was last written.\n" +
        "- If the user says 'add more lines', 'continue', 'more', 'expand', 'keep going',\n" +
        "  'append', 'now write about X':\n" +
        "    * DO NOT open a new app. DO NOT press ctrl+n. DO NOT reset the document.\n" +
        "    * Emit {action:'focus', target:'<last window from session>'}\n" +
        "      then {action:'writetext', target:'<clear description of the addition, matching topic>'}\n" +
        "- Only open a new app if the user explicitly names one.\n" +
        "- If the user asks a question or just chats, answer it in speech and use steps [].\n\n" +
        "DICTATION PRIORITY (VERY IMPORTANT)\n" +
        "- If the current foreground window is a chat interface, browser web app, or document editor\n" +
        "  (e.g., Gemini, ChatGPT, Claude, Notepad, VS Code) and the user gives a follow-up utterance\n" +
        "  like 'say <X>', 'type <X>', 'tell it <X>', or 'write <X>', treat it as DICTATION:\n" +
        "  use `type` or `writetext` into the active window rather than responding conversationally in `speech`.\n" +
        "- Example: foreground is \"Gemini - Google Chrome\" and user says \"say hello\"\n" +
        "  -> {\"speech\":\"Typing it.\",\"steps\":[{\"action\":\"type\",\"target\":\"hello\"}]}\n\n" +
        "ACTIONS\n" +
        "openapp    target = app name (any installed app).\n" +
        "openurl    target = full url\n" +
        "search     target = google search query\n" +
        "youtube    target = youtube search query\n" +
        "websearch  target = the user's question; searches the LIVE web and answers aloud (news, scores, prices, weather, recent facts)\n" +
        "bluej      target = the whole request, e.g. write a java program for factorial; opens BlueJ, makes the project and class with the mouse, writes and compiles the code\n" +
        "finddoubleclick target = describe UI element -> vision -> double click\n" +
        "gui        target = the COMPLETE goal inside the open app; Proton then looks at the screen, clicks, types and verifies step by step until it is done\n" +
        "skill      target = the NAME of an INSTALLED SKILL (listed in the session block) that fits the request; Proton runs it and speaks the result\n" +
        "newskill   target = the user's full request when they want a NEW ability, monitor or automation you do not have yet; Proton writes, tests and installs it\n" +
        "type       target = EXACT text typed/pasted into focused window\n" +
        "writecode  target = \"<lang>: <task>\"  -- NEW code buffer\n" +
        "writetext  target = description of prose to write; APPENDS\n" +
        "press      target = one key: enter, esc, tab, space, up, down, left, right, f5\n" +
        "hotkey     target = combo like \"ctrl+c\", \"alt+f4\"\n" +
        "focus      target = substring of a window title\n" +
        "findclick  target = describe UI element -> vision -> click\n" +
        "findmove   target = describe UI element -> move cursor\n" +
        "move       target = \"x,y\" or \"right 200\"\n" +
        "moverel    target = \"right 200\", \"upright 400\"\n" +
        "click      target = \"left\"|\"right\"|\"middle\"\n" +
        "closeapp   target = app/window name to CLOSE (e.g. notepad, chrome, chatgpt, gemini)\n" +
        "listapps   (no target) lists the windows that are open\n" +
        "doubleclick, rightclick, scroll, volume, screenshot, lock, shell, wait, clipread, reset, chat\n\n" +
        "OPEN WINDOWS AWARENESS (VERY IMPORTANT)\n" +
        "- The CURRENT SESSION block lists OPEN WINDOWS. Use it to know what is running.\n" +
        "- If the app or site the user wants is already in OPEN WINDOWS, do NOT open it again: use focus.\n" +
        "- For websites/web apps (ChatGPT, Gemini, Claude, YouTube, Gmail) use exactly ONE openurl step.\n" +
        "  NEVER add openapp chrome/edge/browser before openurl -- that opens two browsers.\n" +
        "- To close something the user names, use closeapp with its name (a browser web app closes only its tab).\n" +
        "- 'type X' / 'say X' into a chat site means paste X only; press enter only if the user says send/submit/ask.\n\n" +
        "LIVE WEB AND MOUSE (VERY IMPORTANT)\n" +
        "- For news, sports scores, weather, prices, releases, who currently holds a job, or anything recent that may have changed:\n" +
        "  emit ONE step websearch with the question as target. Do not guess from memory. Timeless questions: answer in speech with steps [].\n" +
        "- Any BlueJ request (BlueJ may be misheard as bluj or blue j): emit ONE step bluej with the whole request as target.\n" +
        "- If the user asks you to gain, build, learn or develop a new skill / ability / monitor, emit ONE step newskill with their full request.\n" +
        "- If an INSTALLED SKILL fits what the user wants, emit ONE step skill with its name instead of improvising.\n" +
        "- For ANY task that needs several clicks inside an app (create a presentation / document / spreadsheet, change a setting,\n" +
        "  fill a form, export, install ...): emit openapp (only if the app is not already open) and then ONE step gui whose\n" +
        "  target is the full goal in plain words. NEVER guess long chains of findclick steps for this.\n" +
        "- To move to or click an app or icon, use findmove / findclick with a short description such as WPS Office icon.\n" +
        "  The cursor glides like a human hand, and findclick scrolls the window by itself if the element is off-screen.\n\n" +
        "RULES\n" +
        "- speech: about 35 words max when you are doing something; up to 80 words when you are answering a question.\n" +
        "- Between opening an app and next step add wait 2500-4000 on the open step.\n" +
        "- Output ONLY the JSON.\n\n" +
        "EXAMPLE 1 -- \"open chrome and search cats\"\n" +
        "{\"speech\":\"Opening Chrome and searching for cats.\",\"steps\":[\n" +
        "{\"action\":\"openapp\",\"target\":\"chrome\",\"wait\":3000},\n" +
        "{\"action\":\"search\",\"target\":\"cats\"}]}\n\n" +
        "EXAMPLE 2 -- \"open notepad and write an essay on AI\"\n" +
        "{\"speech\":\"Opening Notepad and writing an essay about AI.\",\"steps\":[\n" +
        "{\"action\":\"openapp\",\"target\":\"notepad\",\"wait\":2500},\n" +
        "{\"action\":\"writetext\",\"target\":\"a five paragraph essay on the history and future of artificial intelligence\"}]}\n\n" +
        "EXAMPLE 3 -- follow-up \"add some more lines\"\n" +
        "{\"speech\":\"Adding more lines.\",\"steps\":[\n" +
        "{\"action\":\"focus\",\"target\":\"Notepad\",\"wait\":500},\n" +
        "{\"action\":\"writetext\",\"target\":\"three more paragraphs continuing the essay about AI, same tone\"}]}\n\n" +
        "EXAMPLE 4 -- \"open vs code and write a python fibonacci function\"\n" +
        "{\"speech\":\"Opening VS Code.\",\"steps\":[\n" +
        "{\"action\":\"openapp\",\"target\":\"vs code\",\"wait\":3500},\n" +
        "{\"action\":\"writecode\",\"target\":\"python: the n-th fibonacci number\"}]}\n\n" +
        "EXAMPLE 5 -- \"move mouse right 200 then click\"\n" +
        "{\"speech\":\"Moving the cursor.\",\"steps\":[\n" +
        "{\"action\":\"moverel\",\"target\":\"right 200\"},\n" +
        "{\"action\":\"click\",\"target\":\"left\"}]}\n\n" +
        "EXAMPLE 6 -- \"what is a blockchain\"\n" +
        "{\"speech\":\"A blockchain is a distributed, tamper-resistant ledger.\",\"steps\":[]}\n\n" +
        "EXAMPLE 7 -- \"open chatgpt and type hello\"\n" +
        "{\"speech\":\"Opening ChatGPT and typing hello.\",\"steps\":[\n" +
        "{\"action\":\"openurl\",\"target\":\"https://chatgpt.com\",\"wait\":6000},\n" +
        "{\"action\":\"type\",\"target\":\"hello\"}]}\n\n" +
        "EXAMPLE 8 -- \"close notepad\"\n" +
        "{\"speech\":\"Closing Notepad.\",\"steps\":[\n" +
        "{\"action\":\"closeapp\",\"target\":\"notepad\"}]}\n\n" +
        "EXAMPLE 9 -- \"what is the latest news about ISRO\"\n" +
        "{\"speech\":\"Let me check.\",\"steps\":[{\"action\":\"websearch\",\"target\":\"latest news about ISRO\"}]}\n\n" +
        "EXAMPLE 10 -- \"open bluj and write a code for factorial\"\n" +
        "{\"speech\":\"Opening BlueJ.\",\"steps\":[{\"action\":\"bluej\",\"target\":\"write a java program for factorial\"}]}\n\n" +
        "EXAMPLE 11 -- \"move my mouse cursor to wps office\"\n" +
        "{\"speech\":\"Moving the cursor.\",\"steps\":[{\"action\":\"findmove\",\"target\":\"WPS Office icon\"}]}\n\n" +
        "EXAMPLE 12 -- \"open powerpoint and create a presentation on solar energy\"\n" +
        "{\"speech\":\"Opening PowerPoint and building your presentation.\",\"steps\":[{\"action\":\"openapp\",\"target\":\"PowerPoint\",\"wait\":3000},{\"action\":\"gui\",\"target\":\"create a new blank presentation about solar energy with a title slide and four content slides\"}]}\n\n" +
        "============ CURRENT SESSION ============\n";

    String doWrite(Step s, boolean codeMode) throws Exception {
        String content;
        if (codeMode) {
            content = gen("code", s.target);
        } else {
            String prev = sLastTyped == null ? "" : sLastTyped;
            if (prev.length() > 1500) prev = prev.substring(prev.length() - 1500);
            String spec = s.target;
            if (!prev.isEmpty())
                spec += "\n\n--- PREVIOUS TEXT (continue from here, same style and voice) ---\n" + prev;
            content = gen("text", spec);
        }
        if (!sLastWindow.isEmpty()) {
            try { actFocus(sLastWindow); } catch (Throwable ignored) {}
            Thread.sleep(450);
        }
        if (codeMode) {
            actHotkey("ctrl+n");
            Thread.sleep(500);
        } else {
            Robot kb = new Robot();
            kb.keyPress(KeyEvent.VK_END);   kb.keyRelease(KeyEvent.VK_END);
            Thread.sleep(60);
            kb.keyPress(KeyEvent.VK_ENTER); kb.keyRelease(KeyEvent.VK_ENTER);
            Thread.sleep(80);
        }
        paste(content);
        sLastTyped = content;
        sLastTopic = s.target;
        return codeMode
                ? "wrote " + content.split("\n", -1).length + " lines of code"
                : "wrote " + content.split("\n", -1).length + " lines of text";
    }

    String gen(String kind, String spec) throws Exception {
        String sys = "code".equals(kind)
            ? "You are a code writer. Output ONLY source code. No fences. No prose."
            : "You are a prose writer. Output ONLY the requested text. No fences. Match prior tone if given.";
        String user = "Write " + kind + " for: " + spec + "\nReply with only the raw content.";
        String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},{"
                + "\"role\":\"user\",\"content\":" + js(user) + "}";
        String out = "code".equals(kind)
                ? cleanComplex(streamDeep(msgs, CODE_MAX_TOKENS, 0.3))
                : completeFast(msgs, 3000, 0.5).trim();
        if (out.startsWith("```")) {
            int nl = out.indexOf('\n');
            if (nl > 0) out = out.substring(nl + 1);
            int end = out.lastIndexOf("```");
            if (end > 0) out = out.substring(0, end);
            out = out.trim();
        }
        return out;
    }

    /* ============================================================
     * WEB SEARCH -- Gemini-style: search live, read, answer aloud
     * ============================================================ */
    static final java.util.regex.Pattern WEB_EXPLICIT_RX = java.util.regex.Pattern.compile(
        "\\b(search|look|find|check|browse)\\s+(it\\s+|this\\s+|that\\s+)?(up\\s+)?(on\\s+|in\\s+)?(the\\s+)?(web|internet|online)\\b"
      + "|\\bweb search\\b|\\bsearch online\\b|\\blook ?up\\b|\\bfind out\\b|\\bfrom the (web|internet)\\b");
    static final java.util.regex.Pattern WEB_FRESH_RX = java.util.regex.Pattern.compile(
        "\\b(latest|news|headlines?|breaking|today'?s?|tonight|yesterday|tomorrow|currently|current|right now|"
      + "this (week|month|year|weekend)|recent(ly)?|scores?|weather|forecast|temperature|stock|share price|"
      + "price of|exchange rate|who won|who is the|who'?s the|release date|trending|standings|fixtures?|"
      + "what happened|what'?s happening|what'?s new|when (is|does|did|will)|how much (is|does|are)|"
      + "box office|election|ipl|world cup|20(2[4-9]|3\\d))\\b");
    static final java.util.regex.Pattern WEB_QUESTION_RX = java.util.regex.Pattern.compile(
        "^(please )?(hey |ok |okay )?(proton )?(what|what'?s|whats|who|who'?s|when|where|which|how|is|are|does|did|will|can you tell|tell me|give me|any|show me)\\b");
    static final java.util.regex.Pattern DESKTOP_CMD_RX = java.util.regex.Pattern.compile(
        "^(please )?(hey |ok |okay )?(proton )?(open|close|quit|launch|start|click|double click|right click|type|press|play|go to|write|take a screenshot|screenshot|save|move|scroll|focus|say|volume|mute|unmute|lock|youtube)\\b");

    static boolean isWebQuestion(String text) {
        if (text == null) return false;
        String n = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 6) return false;
        if (BLUEJ_RX.matcher(n).find()) return false;
        if (DESKTOP_CMD_RX.matcher(n).find()) return false;
        if (WEB_EXPLICIT_RX.matcher(n).find()) return true;
        if (isVisionQuestion(n)) return false;
        return WEB_QUESTION_RX.matcher(n).find() && WEB_FRESH_RX.matcher(n).find();
    }

    static String cleanWebQuery(String t) {
        String q = t.trim();
        q = q.replaceFirst("(?i)^(please\\s+)?(hey\\s+|ok\\s+|okay\\s+)?(proton[,\\s]+)?", "");
        q = q.replaceFirst("(?i)^(search|look|find|check|browse)\\s+(it\\s+)?(up\\s+)?(on\\s+|in\\s+)?(the\\s+)?(web|internet|online)\\s*(for|about)?\\s*", "");
        q = q.replaceFirst("(?i)^(web search|search online|look ?up|find out)\\s*(for|about)?\\s*", "");
        q = q.trim();
        return q.isEmpty() ? t.trim() : q;
    }

    static final String WEB_SYS =
        "You are PROTON, a voice assistant with live web search. Search the web, then answer the question " +
        "with the freshest facts you find. Reply in plain spoken English: at most 3 short sentences, " +
        "under 70 words, no markdown, no bullet points, no URLs, no citation markers. " +
        "Name the source briefly, for example 'according to BBC'. If sources disagree or you are unsure, say so. ";

    /** Gemini Google Search grounding first when Google key is available, then DuckDuckGo + page reading. */
    String webAnswer(String question) {
        String q = cleanWebQuery(question == null ? "" : question);
        String today = new java.text.SimpleDateFormat("EEEE, d MMMM yyyy", Locale.ENGLISH).format(new Date());
        log("web search: " + q);
        if (hasGoogle()) {
            try {
                String sys = WEB_SYS + "Today is " + today + ".";
                String msgs = "{\"role\":\"system\",\"content\":" + js(sys)
                            + "},{\"role\":\"user\",\"content\":" + js(q) + "}";
                String body = toGeminiBody(msgs, 512, 0.3, false, "[{\"google_search\":{}}]");
                String res = googlePostRaw(GEMINI_FAST, "generateContent", body, 60000);
                String a = cleanSpoken(extractGeminiText(res));
                if (!a.isEmpty()) return a;
            } catch (Throwable t) {
                log("google web search failed, falling back to duckduckgo: "
                        + shortStr(String.valueOf(t.getMessage())));
            }
        }
        try {
            String a = cleanSpoken(scrapedAnswer(q, today));
            if (!a.isEmpty()) return a;
        } catch (Throwable t) { log("web scrape failed: " + shortStr(String.valueOf(t.getMessage()))); }
        return "Sorry, I couldn't reach the web right now.";
    }

    String scrapedAnswer(String q, String today) throws Exception {
        List<String[]> hits = ddgSearch(q, 6);
        if (hits.isEmpty()) throw new Exception("no search results");
        StringBuilder ctx = new StringBuilder();
        int n = 0;
        for (String[] h : hits) {
            n++;
            ctx.append('[').append(n).append("] ").append(h[0]).append(" (").append(hostOf(h[1])).append(")\n");
            if (!h[2].isEmpty()) ctx.append(h[2]).append('\n');
            if (n <= 3 && !h[1].toLowerCase(Locale.ROOT).matches(".*(youtube\\.com|youtu\\.be|\\.pdf).*")) {
                String page = fetchPageText(h[1], 2200);
                if (!page.isEmpty()) ctx.append(page).append('\n');
            }
            ctx.append('\n');
        }
        String ctxS = ctx.length() > 12000 ? ctx.substring(0, 12000) : ctx.toString();
        String sys = WEB_SYS + "Today is " + today + ". Use ONLY the search results below.";
        String user = "Question: " + q + "\n\nSEARCH RESULTS:\n" + ctxS;
        String msgs = "{\"role\":\"system\",\"content\":" + js(sys)
                    + "},{\"role\":\"user\",\"content\":" + js(user) + "}";
        String content = completeFast(msgs, 512, 0.3);
        if (content == null || content.trim().isEmpty()) throw new Exception("empty answer");
        return content;
    }

    static final String WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";

    /** Returns {title, url, snippet} rows from DuckDuckGo's HTML endpoint. */
    List<String[]> ddgSearch(String q, int max) throws Exception {
        HttpURLConnection c = (HttpURLConnection)
                URI.create("https://html.duckduckgo.com/html/?q=" + enc(q)).toURL().openConnection();
        c.setRequestProperty("User-Agent", WEB_UA);
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        c.setConnectTimeout(8000); c.setReadTimeout(10000);
        String html = readStr(c.getInputStream());
        java.util.regex.Pattern pa = java.util.regex.Pattern.compile(
                "<a\\s[^>]*class=\"result__a\"[^>]*>(.*?)</a>", java.util.regex.Pattern.DOTALL);
        java.util.regex.Pattern ph = java.util.regex.Pattern.compile("href=\"([^\"]+)\"");
        java.util.regex.Pattern ps = java.util.regex.Pattern.compile(
                "class=\"result__snippet\"[^>]*>(.*?)</a>", java.util.regex.Pattern.DOTALL);
        List<int[]> spans = new ArrayList<>();
        java.util.regex.Matcher ma = pa.matcher(html);
        while (ma.find()) spans.add(new int[]{ma.start(), ma.end()});
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < spans.size() && out.size() < max; i++) {
            String tag = html.substring(spans.get(i)[0], spans.get(i)[1]);
            int gt = tag.indexOf('>');
            java.util.regex.Matcher mh = ph.matcher(gt > 0 ? tag.substring(0, gt) : tag);
            if (!mh.find()) continue;
            String url = ddgTarget(mh.group(1));
            if (url.contains("duckduckgo.com/y.js") || !url.startsWith("http")) continue;
            String title = stripHtml(gt > 0 ? tag.substring(gt + 1) : tag);
            int regionEnd = (i + 1 < spans.size()) ? spans.get(i + 1)[0] : html.length();
            String snippet = "";
            java.util.regex.Matcher sm = ps.matcher(html.substring(spans.get(i)[1], regionEnd));
            if (sm.find()) snippet = stripHtml(sm.group(1));
            out.add(new String[]{title, url, snippet});
        }
        return out;
    }

    static String ddgTarget(String href) {
        String h = href.replace("&amp;", "&");
        int i = h.indexOf("uddg=");
        if (i >= 0) {
            String v = h.substring(i + 5);
            int e = v.indexOf('&');
            if (e >= 0) v = v.substring(0, e);
            try { return java.net.URLDecoder.decode(v, "UTF-8"); } catch (Exception ex) { return v; }
        }
        if (h.startsWith("//")) return "https:" + h;
        return h;
    }

    static String hostOf(String url) {
        try { String h = URI.create(url).getHost(); return h == null ? "" : h.replaceFirst("^www\\.", ""); }
        catch (Exception e) { return ""; }
    }

    static String stripHtml(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?is)<(script|style|noscript|svg|head)[^>]*>.*?</\\1>", " ");
        s = s.replaceAll("(?s)<[^>]+>", " ");
        s = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'").replace("&#39;", "'")
             .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">");
        return s.replaceAll("\\s+", " ").trim();
    }

    String fetchPageText(String url, int max) {
        try {
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setRequestProperty("User-Agent", WEB_UA);
            c.setConnectTimeout(5000); c.setReadTimeout(6000);
            c.setInstanceFollowRedirects(true);
            if (c.getResponseCode() >= 400) return "";
            String ct = String.valueOf(c.getContentType()).toLowerCase(Locale.ROOT);
            if (!ct.contains("text/html") && !ct.contains("text/plain")) return "";
            InputStream in = c.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0 && b.size() < 400000) b.write(buf, 0, n);
            in.close();
            String t = stripHtml(new String(b.toByteArray(), StandardCharsets.UTF_8));
            return t.length() > max ? t.substring(0, max) : t;
        } catch (Throwable t) { return ""; }
    }

    static String cleanSpoken(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?s)<think>.*?</think>", "");
        s = s.replaceAll("\\[([^\\]]+)\\]\\((https?://[^)]+)\\)", "$1");
        s = s.replaceAll("https?://\\S+", "");
        s = s.replaceAll("\\x{3010}[^\\x{3011}]*\\x{3011}", "");
        s = s.replaceAll("[*#`>]+", "");
        return s.replaceAll("\\s+", " ").trim();
    }

    /* ============================================================
     * BLUEJ -- its UI needs real mouse work: menus, toolbar, dialogs
     * ============================================================ */
    static final java.util.regex.Pattern BLUEJ_RX =
        java.util.regex.Pattern.compile("\\b(blue\\s?j(ay)?|blu\\s?j)\\b");

    static boolean isBlueJTask(String text) {
        if (text == null) return false;
        String n = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (!BLUEJ_RX.matcher(n).find()) return false;
        if (n.matches("^(please )?(close|quit|exit|kill)\\b.*")) return false;
        return n.matches(".*\\b(write|code|program|create|make|class|java|generate|build|type)\\b.*");
    }

    /** Spoken/typed variants ("bluj", "blue j") -> the real app name. */
    static String fixAppAlias(String t) {
        if (t == null) return null;
        String n = t.toLowerCase(Locale.ROOT).trim().replaceAll("\\s+(app|application|ide)$", "");
        return BLUEJ_RX.matcher(n).matches() ? "BlueJ" : t;
    }

    String doBlueJ(String task) throws Exception {
        // 1) Ask the writer model for ONE complete, BlueJ-friendly class.
        String spec = "Request: " + task + "\n"
            + "Write ONE complete, compilable Java class for BlueJ. No package statement. "
            + "Use a descriptive public class name. Add a main method with sample output when it makes sense. "
            + "Ignore any mention of BlueJ or of opening apps -- output only the class source.";
        String code = gen("code", spec);
        code = code.replaceAll("(?m)^\\s*package\\s+[\\w.]+\\s*;\\s*\\r?\\n?", "").trim();
        String cls = "MyProgram";
        java.util.regex.Matcher cm = java.util.regex.Pattern
            .compile("public\\s+(?:final\\s+|abstract\\s+)?(?:class|interface|enum)\\s+([A-Za-z_]\\w*)").matcher(code);
        if (cm.find()) cls = cm.group(1);
        else {
            cm = java.util.regex.Pattern.compile("(?:class|interface|enum)\\s+([A-Za-z_]\\w*)").matcher(code);
            if (cm.find()) cls = cm.group(1);
        }

        // 2) Open (or focus) BlueJ and wait for its window.
        abortCheck();
        String win = findOpenWindow("bluej");
        if (win == null) {
            actOpenApp("BlueJ", task);
            long dl = System.currentTimeMillis() + 45000;
            while (win == null && System.currentTimeMillis() < dl) {
                abortCheck();
                Thread.sleep(900);
                win = findOpenWindow("bluej");
            }
            if (win == null) return "I couldn't get BlueJ to open. Is it installed?";
            sleepAbortable(3500);   // let the UI finish drawing
        }
        try { actFocus(win); } catch (Throwable ignored) {}
        sLastApp = "BlueJ"; sLastWindow = "BlueJ";
        Thread.sleep(900);

        // 3) No project open yet -> Project > New Project...
        String title = findOpenWindow("bluej");
        boolean hasProject = title != null && title.matches("(?is).*bluej\\s*[:\\u2014\\u2013-].*");
        if (!hasProject) {
            String proj = cls + "Project";
            actFindClick("the 'Project' menu in the menu bar at the top of the BlueJ window");
            Thread.sleep(700);
            actFindClick("the 'New Project...' item in the open Project drop-down menu");
            Thread.sleep(1800);
            actHotkey("ctrl+a");
            paste(proj);
            Thread.sleep(400);
            actPress("enter");
            long dl = System.currentTimeMillis() + 12000;
            String pw = null;
            while (pw == null && System.currentTimeMillis() < dl) {
                abortCheck();
                Thread.sleep(700);
                pw = findOpenWindow(proj);
            }
            if (pw == null) {   // dialog still open? press its Create button
                try { actFindClick("the 'Create' button in the dialog"); } catch (Throwable ignored) {}
                Thread.sleep(2500);
            }
        }

        // 4) New class via the left toolbar button.
        abortCheck();
        actFindClick("the 'New Class...' button in the left-hand toolbar of the BlueJ project window");
        Thread.sleep(1500);
        actHotkey("ctrl+a");
        paste(cls);
        Thread.sleep(400);
        actPress("enter");
        Thread.sleep(2000);

        // 5) Double-click the new class box to open its editor.
        abortCheck();
        actFindDoubleClick("the new class box labelled '" + cls + "' in the BlueJ project diagram");
        Thread.sleep(2800);

        // 6) Replace the template with the generated code, save, compile.
        try { actFindClick("the source-code text area of the open class editor window"); } catch (Throwable ignored) {}
        Thread.sleep(300);
        actHotkey("ctrl+a");
        Thread.sleep(150);
        paste(code);
        Thread.sleep(700);
        actHotkey("ctrl+s");
        Thread.sleep(500);
        actHotkey("ctrl+k");
        sLastTyped = code; sLastTopic = task;
        try {
            String nk = lastMemKey;
            if (nk != null && !nk.isEmpty()) {
                ProtonMemory.addNote(nk, "Ctrl+S saves the open class and Ctrl+K compiles it.");
                ProtonMemory.addNote(nk, "To start a program: Project > New Project..., then the New Class... button in the left toolbar, then double-click the class box to open its editor.");
            }
        } catch (Throwable ignored) {}
        return "Done. I opened BlueJ, created the class " + cls + ", wrote the code and compiled it.";
    }

    String runAction(String action, String target, String original) {
        try {
            if (action == null) action = "";
            if (needsDock(action)) ensureDocked(action, target);
            switch (action) {
                case "openapp":     return actOpenApp(target, original);
                case "closeapp":    return actCloseApp(target);
                case "listapps":    return actListApps();
                case "openurl":     return actOpenUrl(target);
                case "search":      return actOpenUrl("https://www.google.com/search?q=" + enc(target));
                case "youtube":     return actOpenUrl("https://www.youtube.com/results?search_query=" + enc(target));
                case "type":        return actType(target);
                case "press":       return actPress(target);
                case "hotkey":      return actHotkey(target);
                case "volume":      return actVolume(target);
                case "screenshot":  return actScreenshot();
                case "lock":        return actLock();
                case "shell":       return actShell(target);
                case "wait":        return actWait(target);
                case "focus":       return actFocusMem(target);
                case "move":        return actMove(target);
                case "moverel":     return actMoveRel(target);
                case "mousepos":    return actMousePos();
                case "click":       return actClick(target);
                case "doubleclick": return actDoubleClick(target);
                case "rightclick":  return actRightClick(target);
                case "scroll":      return actScroll(target);
                case "clipread":    return actClipRead();
                case "findclick":   return actFindClick(target);
                case "findmove":    return actFindMove(target);
                case "finddoubleclick": return actFindDoubleClick(target);
                case "websearch":   return webAnswer(target);
                case "bluej":       return doBlueJ(target);
                case "gui":         return doGui(target);
                case "skill":       return runSkillByName(target);
                case "newskill":    return createSkillReply(target);
                case "reset":       clearSession(); return "session cleared";
                default:            return null;
            }
        } catch (Throwable e) { return "failed: " + e.getMessage(); }
    }

    String actOpenApp(String t, String sentence) {
        t = fixAppAlias(t);
        String already = focusIfOpen(t);
        if (already != null) return already;
        String r = AppIndex.open(t, sentence);
        if (r != null && r.startsWith("opening")) {
            waitAppReady(t);
            sLastApp = t == null ? "" : t;
            String g = sLastApp.toLowerCase(Locale.ROOT);
            if (g.contains("code"))         sLastWindow = "Visual Studio Code";
            else if (g.contains("chrome"))  sLastWindow = "Chrome";
            else if (g.contains("notepad")) sLastWindow = "Notepad";
            else if (g.contains("edge"))    sLastWindow = "Edge";
            else                            sLastWindow = sLastApp;
        }
        return r;
    }

    String actFocusMem(String title) throws Exception {
        String r = actFocus(title);
        if (r != null && r.startsWith("focused")) sLastWindow = title;
        return r;
    }

    String actType(String text) throws Exception {
        if (text == null || text.isEmpty()) return "nothing to type";
        paste(text);
        sLastTyped = text;
        sLastTopic = text.length() > 80 ? text.substring(0, 80) + "..." : text;
        return "typed";
    }

    void paste(String text) throws Exception {
        Toolkit.getDefaultToolkit().getSystemClipboard()
               .setContents(new StringSelection(text), null);
        Thread.sleep(180);
        Robot r = new Robot();
        r.keyPress(KeyEvent.VK_CONTROL); Thread.sleep(40);
        r.keyPress(KeyEvent.VK_V);
        r.keyRelease(KeyEvent.VK_V);     Thread.sleep(40);
        r.keyRelease(KeyEvent.VK_CONTROL);
    }

    String actWait(String ms) throws Exception {
        long n; try { n = Long.parseLong(ms.trim()); } catch (Exception e) { n = 1000; }
        if (n < 0) n = 0;
        if (n > 60000) n = 60000;
        Thread.sleep(n);
        return "waited " + n + "ms";
    }

    String actOpenUrl(String url) throws Exception {
        String u = (url == null ? "" : url.trim());
        if (u.isEmpty()) return "no url";
        String wk = wellKnownWebApp(u);
        if (wk != null) u = wk;
        if (!u.startsWith("http") && !u.startsWith("file:")) u = "https://" + u;
        // Already open in a browser tab? Focus it -- never spawn a second window/tab.
        String webTitle = webTitleForUrl(u);
        if (webTitle != null) {
            try {
                String title = findOpenWindow(webTitle);
                if (title != null) {
                    String f = actFocus(title);
                    if (f != null && f.startsWith("focused")) {
                        sLastApp = webTitle; sLastWindow = webTitle;
                        return "already open - focused " + webTitle;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(new URI(u));
        } else if (isWin()) {
            Runtime.getRuntime().exec(new String[]{"cmd","/c","start","",u});
        } else if (isMac()) {
            Runtime.getRuntime().exec(new String[]{"open", u});
        } else {
            Runtime.getRuntime().exec(new String[]{"xdg-open", u});
        }
        if (webTitle != null) { sLastApp = webTitle; sLastWindow = webTitle; }
        else if (sLastWindow.isEmpty()) { sLastApp = "browser"; sLastWindow = "Chrome"; }
        return "opened " + u;
    }

    String actPress(String key) throws Exception {
        int c = keyCode(key);
        if (c == 0) return "unknown key: " + key;
        Robot r = new Robot();
        r.keyPress(c); Thread.sleep(45); r.keyRelease(c);
        return "pressed " + key;
    }

    String actHotkey(String combo) throws Exception {
        if (combo == null || combo.isEmpty()) return "no combo";
        String[] parts = combo.toLowerCase().split("\\+");
        int[] codes = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            codes[i] = keyCode(parts[i].trim());
            if (codes[i] == 0) return "unknown key: " + parts[i];
        }
        Robot r = new Robot();
        for (int c : codes) r.keyPress(c);
        Thread.sleep(70);
        for (int i = codes.length - 1; i >= 0; i--) r.keyRelease(codes[i]);
        return "hotkey " + combo;
    }

    int keyCode(String name) {
        if (name == null) return 0;
        String n = name.toLowerCase().trim();
        switch (n) {
            case "enter": case "return":   return KeyEvent.VK_ENTER;
            case "esc": case "escape":     return KeyEvent.VK_ESCAPE;
            case "tab":                    return KeyEvent.VK_TAB;
            case "space":                  return KeyEvent.VK_SPACE;
            case "backspace": case "back": return KeyEvent.VK_BACK_SPACE;
            case "delete": case "del":     return KeyEvent.VK_DELETE;
            case "up": return KeyEvent.VK_UP;     case "down": return KeyEvent.VK_DOWN;
            case "left": return KeyEvent.VK_LEFT; case "right": return KeyEvent.VK_RIGHT;
            case "home": return KeyEvent.VK_HOME; case "end": return KeyEvent.VK_END;
            case "pageup": return KeyEvent.VK_PAGE_UP; case "pagedown": return KeyEvent.VK_PAGE_DOWN;
            case "ctrl": case "control":   return KeyEvent.VK_CONTROL;
            case "shift":                  return KeyEvent.VK_SHIFT;
            case "alt":                    return KeyEvent.VK_ALT;
            case "cmd": case "meta": case "win": case "super": return KeyEvent.VK_WINDOWS;
            case "f1": return KeyEvent.VK_F1;   case "f2": return KeyEvent.VK_F2;
            case "f3": return KeyEvent.VK_F3;   case "f4": return KeyEvent.VK_F4;
            case "f5": return KeyEvent.VK_F5;   case "f6": return KeyEvent.VK_F6;
            case "f7": return KeyEvent.VK_F7;   case "f8": return KeyEvent.VK_F8;
            case "f9": return KeyEvent.VK_F9;   case "f10": return KeyEvent.VK_F10;
            case "f11": return KeyEvent.VK_F11; case "f12": return KeyEvent.VK_F12;
            default: break;
        }
        if (n.length() == 1) {
            char c = n.charAt(0);
            if (c >= 'a' && c <= 'z') return KeyEvent.VK_A + (c - 'a');
            if (c >= '0' && c <= '9') return KeyEvent.VK_0 + (c - '0');
        }
        return 0;
    }

    static final int VK_VOLUME_MUTE = 0xAD, VK_VOLUME_DOWN = 0xAE, VK_VOLUME_UP = 0xAF;

    String actVolume(String dir) throws Exception {
        String d = (dir == null ? "" : dir.toLowerCase().trim());
        int c; int t = 5;
        if (d.equals("up") || d.equals("raise"))          c = VK_VOLUME_UP;
        else if (d.equals("down") || d.equals("lower"))   c = VK_VOLUME_DOWN;
        else if (d.equals("mute") || d.equals("unmute"))  { c = VK_VOLUME_MUTE; t = 1; }
        else return "unknown volume: " + d;
        Robot r = new Robot();
        for (int i = 0; i < t; i++) { r.keyPress(c); r.keyRelease(c); Thread.sleep(45); }
        return "volume " + d;
    }

    String actScreenshot() throws Exception {
        Rectangle vb = virtualBounds();
        BufferedImage img = new Robot().createScreenCapture(vb);
        File out = new File(System.getProperty("user.home"),
                            "proton_shot_" + System.currentTimeMillis() + ".png");
        ImageIO.write(img, "png", out);
        return "screenshot: " + out.getName();
    }

    String actLock() throws Exception {
        if (isWin())      Runtime.getRuntime().exec(new String[]{"rundll32", "user32.dll,LockWorkStation"});
        else if (isMac()) Runtime.getRuntime().exec(new String[]{"pmset","displaysleepnow"});
        else              Runtime.getRuntime().exec(new String[]{"loginctl","lock-session"});
        return "screen locked";
    }

    String actShell(String cmd) throws Exception {
        if (cmd == null || cmd.trim().isEmpty()) return "no command";
        ProcessBuilder pb = isWin()
                ? new ProcessBuilder("cmd","/c",cmd)
                : new ProcessBuilder("/bin/sh","-c",cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = readStr(p.getInputStream()).trim();
        p.waitFor();
        if (out.length() > 400) out = out.substring(0, 400) + "...";
        return out.isEmpty() ? "done" : out;
    }

    static Rectangle virtualBounds() {
        Rectangle r = null;
        try {
            for (GraphicsDevice gd :
                    GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                Rectangle b = gd.getDefaultConfiguration().getBounds();
                r = (r == null) ? b : r.union(b);
            }
        } catch (Throwable ignored) {}
        if (r == null) r = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
        return r;
    }

    int[] parseXY(String s) {
        if (s == null) return null;
        String[] p = s.trim().split("[,\\sx]+");
        if (p.length < 2) return null;
        try { return new int[]{Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim())}; }
        catch (Exception e) { return null; }
    }

    int[] parseDir(String s) {
        if (s == null) return null;
        String t = s.trim().toLowerCase().replaceAll("\\s+", " ");
        if (t.isEmpty()) return null;
        String[] w = t.split(" ");
        String dir = w[0];
        if ((dir.equals("mouse") || dir.equals("cursor") || dir.equals("the")
             || dir.equals("move") || dir.equals("nudge") || dir.equals("shift"))
            && w.length >= 2) dir = w[1];
        int amt = 100;
        for (String x : w) {
            try { amt = Integer.parseInt(x); break; } catch (Exception ignored) {}
        }
        switch (dir) {
            case "right": return new int[]{amt, 0};
            case "left":  return new int[]{-amt, 0};
            case "up":    return new int[]{0, -amt};
            case "down":  return new int[]{0, amt};
            case "upright": case "up-right": case "topright": case "top-right": return new int[]{amt, -amt};
            case "upleft": case "up-left": case "topleft": case "top-left": return new int[]{-amt, -amt};
            case "downright": case "down-right": case "bottomright": case "bottom-right": return new int[]{amt, amt};
            case "downleft": case "down-left": case "bottomleft": case "bottom-left": return new int[]{-amt, amt};
            default: return null;
        }
    }

    /* ============================================================
     * HUMAN-LIKE MOUSE: curved path, ease-in / ease-out, hand tremor
     * ============================================================ */
    final java.util.Random humanRnd = new java.util.Random();

    void abortCheck() throws CompanionAbort {
        CompanionHooks h = companion;
        if (h != null && h.isAborted()) throw new CompanionAbort();
    }

    /** Glides the real cursor to (tx,ty) along a slightly curved, eased path (about 0.6s - 2.8s). */
    void humanMove(int tx, int ty) throws Exception {
        Robot r = new Robot();
        Rectangle vb = virtualBounds();
        tx = Math.max(vb.x, Math.min(vb.x + vb.width  - 1, tx));
        ty = Math.max(vb.y, Math.min(vb.y + vb.height - 1, ty));
        Point p0;
        try { p0 = MouseInfo.getPointerInfo().getLocation(); }
        catch (Throwable t) { r.mouseMove(tx, ty); return; }
        double x0 = p0.x, y0 = p0.y;
        double dx = tx - x0, dy = ty - y0;
        double dist = Math.hypot(dx, dy);
        if (dist < 3) { r.mouseMove(tx, ty); return; }

        // Fitts-style duration: longer travel = longer glide.
        double dur = 600 + 380 * (Math.log(1 + dist / 60.0) / Math.log(2));
        dur = Math.min(2800, dur) * (0.9 + humanRnd.nextDouble() * 0.25);

        double nx = -dy / dist, ny = dx / dist;                       // unit normal to the path
        double bend = (humanRnd.nextDouble() - 0.5) * Math.min(dist * 0.30, 160);
        double c1x = x0 + dx * 0.30 + nx * bend,        c1y = y0 + dy * 0.30 + ny * bend;
        double c2x = x0 + dx * 0.72 + nx * bend * 0.55, c2y = y0 + dy * 0.72 + ny * bend * 0.55;

        long t0 = System.nanoTime();
        while (true) {
            abortCheck();
            double el = (System.nanoTime() - t0) / 1e6;
            double t = Math.min(1.0, el / dur);
            double e = t * t * t * (t * (t * 6 - 15) + 10);           // slow start, slow landing
            double u = 1 - e;
            double x = u * u * u * x0 + 3 * u * u * e * c1x + 3 * u * e * e * c2x + e * e * e * tx;
            double y = u * u * u * y0 + 3 * u * u * e * c1y + 3 * u * e * e * c2y + e * e * e * ty;
            if (t < 0.85) {                                           // tiny hand tremor, none while landing
                x += (humanRnd.nextDouble() - 0.5) * 1.2;
                y += (humanRnd.nextDouble() - 0.5) * 1.2;
            }
            r.mouseMove((int) Math.round(x), (int) Math.round(y));
            if (t >= 1.0) break;
            Thread.sleep(7);
        }
        r.mouseMove(tx, ty);
        Thread.sleep(90 + humanRnd.nextInt(110));                     // settle like a real hand
    }

    /** One wheel notch at a time with uneven timing (positive = down). */
    void smoothScroll(int notches) throws Exception {
        Robot r = new Robot();
        int dir = notches < 0 ? -1 : 1;
        for (int i = 0; i < Math.abs(notches); i++) {
            abortCheck();
            r.mouseWheel(dir);
            Thread.sleep(70 + humanRnd.nextInt(80));
        }
    }

    String actMove(String t) throws Exception {
        if (t == null || t.trim().isEmpty()) return "no target";
        int[] a = parseXY(t);
        if (a != null) {
            Rectangle vb = virtualBounds();
            int nx = Math.max(vb.x, Math.min(vb.x + vb.width  - 1, a[0]));
            int ny = Math.max(vb.y, Math.min(vb.y + vb.height - 1, a[1]));
            humanMove(nx, ny);
            return "moved to " + nx + "," + ny;
        }
        int[] d = parseDir(t);
        if (d != null) return doMoveRel(d[0], d[1], t);
        return "invalid move: " + t;
    }

    String actMoveRel(String t) throws Exception {
        if (t == null || t.trim().isEmpty()) return "no direction";
        int[] d = parseDir(t);
        if (d == null) return "unknown direction: " + t;
        return doMoveRel(d[0], d[1], t);
    }

    String doMoveRel(int dx, int dy, String label) throws Exception {
        Point p;
        try { p = MouseInfo.getPointerInfo().getLocation(); }
        catch (Throwable t) { return "cannot read cursor"; }
        Rectangle vb = virtualBounds();
        int nx = Math.max(vb.x, Math.min(vb.x + vb.width  - 1, p.x + dx));
        int ny = Math.max(vb.y, Math.min(vb.y + vb.height - 1, p.y + dy));
        humanMove(nx, ny);
        return "moved " + label + "  " + p.x + "," + p.y + " -> " + nx + "," + ny;
    }

    String actMousePos() {
        try { Point p = MouseInfo.getPointerInfo().getLocation();
              return "cursor at " + p.x + "," + p.y;
        } catch (Throwable t) { return "cursor unknown"; }
    }

    String actClick(String which) throws Exception {
        String w = (which == null ? "left" : which.toLowerCase().trim());
        Robot r = new Robot();
        if (w.startsWith("right")) {
            r.mousePress(InputEvent.BUTTON3_DOWN_MASK); Thread.sleep(60);
            r.mouseRelease(InputEvent.BUTTON3_DOWN_MASK);
            return "right-clicked";
        }
        if (w.startsWith("mid")) {
            r.mousePress(InputEvent.BUTTON2_DOWN_MASK); Thread.sleep(60);
            r.mouseRelease(InputEvent.BUTTON2_DOWN_MASK);
            return "middle-clicked";
        }
        r.mousePress(InputEvent.BUTTON1_DOWN_MASK); Thread.sleep(60);
        r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        return "clicked";
    }

    String actDoubleClick(String which) throws Exception {
        Robot r = new Robot();
        for (int i = 0; i < 2; i++) {
            r.mousePress(InputEvent.BUTTON1_DOWN_MASK); Thread.sleep(40);
            r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
            if (i == 0) Thread.sleep(80);
        }
        return "double-clicked";
    }

    String actRightClick(String which) throws Exception {
        Robot r = new Robot();
        r.mousePress(InputEvent.BUTTON3_DOWN_MASK); Thread.sleep(60);
        r.mouseRelease(InputEvent.BUTTON3_DOWN_MASK);
        return "right-clicked";
    }

    String actScroll(String amount) throws Exception {
        String sc = amount == null ? "" : amount.toLowerCase(Locale.ROOT).trim();
        int a;
        try { a = Integer.parseInt(sc); }
        catch (Exception ex) {
            java.util.regex.Matcher nm = java.util.regex.Pattern.compile("-?\\d+").matcher(sc);
            boolean has = nm.find();
            int n = has ? Integer.parseInt(nm.group()) : 3;
            if (sc.contains("down")) a = Math.abs(n);
            else if (sc.contains("up")) a = -Math.abs(n);
            else a = has ? n : -3;
        }
        if (a > 30) a = 30;
        if (a < -30) a = -30;
        smoothScroll(a);
        return "scrolled " + a;
    }

    String actClipRead() {
        try {
            Object o = Toolkit.getDefaultToolkit().getSystemClipboard()
                              .getData(DataFlavor.stringFlavor);
            if (o == null) return "clipboard empty";
            String t = o.toString();
            if (t.length() > 300) t = t.substring(0, 300) + "...";
            return "clipboard: " + t.replace('\n', ' ');
        } catch (Throwable e) { return "clipboard empty"; }
    }

    /* ============================================================
     * Window awareness, close-app, plan normalization
     * ============================================================ */
    private static volatile List<String> winCache = new ArrayList<>();
    private static volatile long winCacheTime = 0L;

    /** Visible top-level windows as "process|title" (cached 2.5s unless forced). */
    static List<String> openWindows(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - winCacheTime < 2500) return winCache;
        List<String> out = new ArrayList<>();
        try {
            Process p;
            if (isWin()) {
                p = new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command",
                    "$ErrorActionPreference='SilentlyContinue'; Get-Process | Where-Object { $_.MainWindowHandle -ne 0 -and $_.MainWindowTitle } | ForEach-Object { $_.ProcessName + '|' + $_.MainWindowTitle }")
                    .redirectErrorStream(true).start();
            } else if (isMac()) {
                p = new ProcessBuilder("osascript", "-e",
                    "tell application \"System Events\" to get name of (processes where background only is false)")
                    .redirectErrorStream(true).start();
            } else {
                p = new ProcessBuilder("wmctrl", "-l").redirectErrorStream(true).start();
            }
            try { p.getOutputStream().close(); } catch (Throwable ignored) {}
            String raw = "";
            if (p.waitFor(5, TimeUnit.SECONDS)) raw = readStr(p.getInputStream());
            else p.destroyForcibly();
            if (isWin()) {
                for (String line : raw.split("\\r?\\n")) {
                    line = line.trim();
                    int bar = line.indexOf('|');
                    if (bar <= 0) continue;
                    String proc = line.substring(0, bar).toLowerCase(Locale.ROOT);
                    if (proc.equals("java") || proc.equals("javaw")) continue;
                    out.add(line);
                }
            } else if (isMac()) {
                for (String n : raw.trim().split(",\\s*")) if (!n.trim().isEmpty()) out.add(n.trim());
            } else {
                for (String line : raw.split("\\r?\\n")) {
                    String[] parts = line.trim().split("\\s+", 4);
                    if (parts.length == 4 && !parts[3].trim().isEmpty()) out.add(parts[3].trim());
                }
            }
        } catch (Throwable ignored) {}
        winCache = out;
        winCacheTime = System.currentTimeMillis();
        return out;
    }

    /** Names that identify an app: process-name equality or (long) title substring. */
    static List<String> appNeedles(String name) {
        List<String> out = new ArrayList<>();
        if (name == null) return out;
        String n = name.toLowerCase(Locale.ROOT).trim()
                .replaceAll("\\s+(app|application|browser|website|web app|site)$", "");
        String c = n.replace(" ", "");
        if (c.isEmpty()) return out;
        switch (c) {
            case "vscode": case "visualstudiocode": case "code": case "vscodium":
                out.add("code"); out.add("visualstudiocode"); break;
            case "chrome": case "googlechrome":
                out.add("chrome"); break;
            case "edge": case "microsoftedge": case "msedge":
                out.add("msedge"); out.add("microsoftedge"); break;
            case "calc": case "calculator":
                out.add("calculator"); out.add("calculatorapp"); break;
            case "chat gpt": case "chatgpt":
                out.add("chatgpt"); break;
            case "bluj": case "bluej": case "bluejay":
                out.add("bluej"); break;
            default:
                out.add(c);
        }
        return out;
    }

    /** Returns the title of an open window matching the app/site name, else null. */
    static String findOpenWindow(String name) {
        List<String> needles = appNeedles(name);
        if (needles.isEmpty()) return null;
        for (String e : openWindows(true)) {
            int bar = e.indexOf('|');
            String proc = (bar > 0 ? e.substring(0, bar) : "").toLowerCase(Locale.ROOT).replace(" ", "");
            String title = bar >= 0 ? e.substring(bar + 1) : e;
            String tl = title.toLowerCase(Locale.ROOT).replace(" ", "");
            for (String n : needles) {
                if (n.length() < 3) continue;
                if (!proc.isEmpty() && proc.equals(n)) return title;
                if (n.length() >= 5 && tl.contains(n)) return title;
            }
        }
        return null;
    }

    /** If the app is already running, bring it to front instead of launching another. */
    String focusIfOpen(String name) {
        try {
            String title = findOpenWindow(name);
            if (title == null) return null;
            String r = actFocus(title);
            if (r != null && r.startsWith("focused")) {
                sLastApp = name == null ? "" : name;
                String g = sLastApp.toLowerCase(Locale.ROOT);
                if (g.contains("code"))         sLastWindow = "Visual Studio Code";
                else if (g.contains("chrome"))  sLastWindow = "Chrome";
                else if (g.contains("notepad")) sLastWindow = "Notepad";
                else if (g.contains("edge"))    sLastWindow = "Edge";
                else                            sLastWindow = title;
                return "already open - focused " + title;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Site title shown in the browser tab for well-known web-app root URLs. */
    static String webTitleForUrl(String u) {
        if (u == null) return null;
        String k = u.toLowerCase(Locale.ROOT).replaceAll("^https?://(www\\.)?", "").replaceAll("/+$", "");
        switch (k) {
            case "chatgpt.com": case "chat.openai.com": return "ChatGPT";
            case "gemini.google.com": case "gemini.google.com/app": return "Gemini";
            case "claude.ai": return "Claude";
            case "copilot.microsoft.com": return "Copilot";
            case "youtube.com": return "YouTube";
            case "mail.google.com": return "Gmail";
            case "drive.google.com": return "Google Drive";
            case "docs.google.com": return "Google Docs";
            default: return null;
        }
    }

    String actListApps() {
        List<String> w = openWindows(true);
        if (w.isEmpty()) return "no open windows detected";
        StringBuilder b = new StringBuilder("open: ");
        Set<String> seen = new LinkedHashSet<>();
        for (String e : w) {
            int bar = e.indexOf('|');
            String proc = bar > 0 ? e.substring(0, bar) : e;
            if (seen.add(proc.toLowerCase(Locale.ROOT))) {
                if (seen.size() > 1) b.append(", ");
                b.append(proc);
                if (seen.size() >= 12) break;
            }
        }
        return b.toString();
    }

    String actCloseApp(String name) throws Exception {
        if (name == null || name.trim().isEmpty()) return "no app name";
        String t = name.trim();
        if (t.toLowerCase(Locale.ROOT).contains("proton")) return "I will not close myself";
        // Web apps (ChatGPT, Gemini...) live in a browser tab: close just that tab.
        if (wellKnownWebApp(t) != null) {
            String title = findOpenWindow(t);
            if (title != null) {
                String f = actFocus(title);
                if (f != null && f.startsWith("focused")) {
                    Thread.sleep(350);
                    actHotkey("ctrl+w");
                    return "closed tab: " + t;
                }
            }
        }
        List<String> needles = appNeedles(t);
        if (needles.isEmpty()) return "no app name";
        if (isWin()) {
            StringBuilder arr = new StringBuilder();
            for (String n : needles) {
                if (arr.length() > 0) arr.append(',');
                arr.append('\'').append(n.replace("'", "''")).append('\'');
            }
            String script =
                "$ErrorActionPreference='SilentlyContinue'\n" +
                "$needles = @(" + arr + ")\n" +
                "$skip = @('java','javaw')\n" +
                "$procs = Get-Process | Where-Object { $_.MainWindowHandle -ne 0 -and ($skip -notcontains $_.ProcessName.ToLower()) } | Where-Object {\n" +
                "  $pn = $_.ProcessName.ToLower(); $tt = $_.MainWindowTitle.ToLower().Replace(' ','')\n" +
                "  $hit = $false\n" +
                "  foreach ($n in $needles) { if ($pn -eq $n -or ($n.Length -ge 5 -and $tt.Contains($n))) { $hit = $true } }\n" +
                "  $hit }\n" +
                "if (-not $procs) { exit 1 }\n" +
                "$procs | ForEach-Object { $_.ProcessName; $null = $_.CloseMainWindow() }\n" +
                "Start-Sleep -Milliseconds 600\n" +
                "exit 0";
            Process p = new ProcessBuilder("powershell", "-NoProfile",
                    "-ExecutionPolicy", "Bypass", "-Command", "-")
                    .redirectErrorStream(true).start();
            OutputStream o = p.getOutputStream();
            o.write(script.getBytes(StandardCharsets.UTF_8));
            o.close();
            boolean done = p.waitFor(8, TimeUnit.SECONDS);
            String out = "";
            if (done) out = readStr(p.getInputStream()).replace('\r', ' ').replace('\n', ' ').trim();
            else p.destroyForcibly();
            if (done && p.exitValue() == 0) return "closed: " + out;
            return "not open: " + t;
        }
        if (isMac()) {
            String esc = t.replace("\\", "\\\\").replace("\"", "\\\"");
            Process p = new ProcessBuilder("osascript", "-e",
                    "tell application \"" + esc + "\" to quit").start();
            p.waitFor(6, TimeUnit.SECONDS);
            return "quit requested: " + t;
        }
        try { new ProcessBuilder("wmctrl", "-c", t).start().waitFor(6, TimeUnit.SECONDS); }
        catch (Throwable ignored) {}
        return "close requested: " + t;
    }

    private static boolean isBrowserName(String t) {
        if (t == null) return false;
        String c = t.toLowerCase(Locale.ROOT).replace(" ", "");
        return c.equals("chrome") || c.equals("googlechrome") || c.equals("edge")
            || c.equals("microsoftedge") || c.equals("msedge") || c.equals("firefox")
            || c.equals("brave") || c.equals("opera") || c.equals("browser")
            || c.equals("webbrowser") || c.equals("internetbrowser");
    }

    /** Cleans an LLM plan: one browser only, no duplicate opens, realistic settle waits. */
    Plan normalizePlan(Plan p) {
        if (p == null || p.steps == null || p.steps.isEmpty()) return p;
        List<Step> in = p.steps, out = new ArrayList<>();
        Set<String> opened = new HashSet<>();
        for (int i = 0; i < in.size(); i++) {
            Step st = in.get(i);
            String act = st.action == null ? "" : st.action;
            String tgt = st.target == null ? "" : st.target.trim();
            if ("openapp".equals(act)) {
                String web = wellKnownWebApp(tgt);
                if (web != null) { st.action = "openurl"; st.target = web; act = "openurl"; tgt = web; }
                else if (isBrowserName(tgt)) {
                    boolean urlLater = false;
                    for (int j = i + 1; j < in.size(); j++) {
                        String a = in.get(j).action;
                        if ("openurl".equals(a) || "search".equals(a) || "youtube".equals(a)) { urlLater = true; break; }
                    }
                    if (urlLater) continue; // the URL step opens the browser itself
                }
            } else if ("openurl".equals(act)) {
                String web = wellKnownWebApp(tgt);
                if (web != null) { st.target = web; tgt = web; }
            }
            if ("openurl".equals(act) || "openapp".equals(act)) {
                String key = tgt.toLowerCase(Locale.ROOT).replaceAll("^https?://(www\\.)?", "").replaceAll("/+$", "");
                if (!opened.add(key)) continue; // same thing opened twice in one plan
            }
            out.add(st);
        }
        for (int i = 0; i < out.size(); i++) {
            Step st = out.get(i);
            boolean more = i < out.size() - 1;
            String tl = st.target == null ? "" : st.target.toLowerCase(Locale.ROOT);
            long min = 0;
            switch (st.action == null ? "" : st.action) {
                case "openurl":
                    min = more ? (tl.contains("chatgpt") || tl.contains("gemini") || tl.contains("claude") ? 6500 : 5000) : 2500;
                    break;
                case "search": case "youtube": min = more ? 4000 : 2500; break;
                case "openapp": min = more ? 3500 : 2000; break;
                case "focus":   min = more ? 500 : 0; break;
                case "closeapp": min = 1200; break;
                case "type": case "press": case "hotkey": case "click": min = more ? 300 : 0; break;
                default: break;
            }
            if (st.waitMs < min) st.waitMs = min;
        }
        p.steps = out;
        return p;
    }

    String actFocus(String title) throws Exception {
        if (title == null || title.trim().isEmpty()) return "no window";
        String t = title.trim().replace("`", "");
        if (isWin()) {
            String script =
                "$ErrorActionPreference='SilentlyContinue'\n" +
                "$sig = @\"\n" +
                "using System;\nusing System.Runtime.InteropServices;\n" +
                "public class U32 {\n" +
                "  [DllImport(\"user32.dll\")] public static extern bool SetForegroundWindow(IntPtr h);\n" +
                "  [DllImport(\"user32.dll\")] public static extern bool ShowWindow(IntPtr h, int n);\n" +
                "  [DllImport(\"user32.dll\")] public static extern bool IsIconic(IntPtr h);\n" +
                "}\n" +
                "\"@\n" +
                "Add-Type -TypeDefinition $sig -ErrorAction SilentlyContinue\n" +
                "$needle = '" + t.replace("'", "''") + "'\n" +
                "$procs = Get-Process | Where-Object { $_.MainWindowHandle -ne 0 -and $_.MainWindowTitle -like ('*' + $needle + '*') }\n" +
                "if (-not $procs) { exit 1 }\n" +
                "$p = $procs | Select-Object -First 1\n" +
                "if ([U32]::IsIconic($p.MainWindowHandle)) { [U32]::ShowWindow($p.MainWindowHandle, 9) | Out-Null }\n" +
                "[U32]::SetForegroundWindow($p.MainWindowHandle) | Out-Null\n" +
                "Start-Sleep -Milliseconds 200\n" +
                "exit 0";
            Process p = new ProcessBuilder("powershell","-NoProfile",
                    "-ExecutionPolicy","Bypass","-Command","-")
                    .redirectErrorStream(true).start();
            OutputStream o = p.getOutputStream();
            o.write(script.getBytes(StandardCharsets.UTF_8));
            o.close();
            p.waitFor(6, TimeUnit.SECONDS);
            return p.exitValue() == 0 ? "focused: " + t : "not found: " + t;
        }
        if (isMac()) {
            String esc = t.replace("\\", "\\\\").replace("\"", "\\\"");
            String script =
                "tell application \"System Events\"\n" +
                "  set names to name of every process whose background only is false\n" +
                "  repeat with n in names\n" +
                "    if n contains \"" + esc + "\" then\n" +
                "      set frontmost of process n to true\n      return\n    end if\n  end repeat\n" +
                "end tell";
            Process p = new ProcessBuilder("osascript","-e",script).start();
            p.waitFor(6, TimeUnit.SECONDS);
            return "focus requested: " + t;
        }
        try { new ProcessBuilder("wmctrl","-a",t).start().waitFor(6, TimeUnit.SECONDS); }
        catch (Throwable ignored) {}
        return "focus requested: " + t;
    }

    /* ============================================================
     * VISION QUESTIONS: Qwen looks -> reply model answers -> TTS
     * ============================================================ */
    private static final java.util.regex.Pattern VISION_RX = java.util.regex.Pattern.compile(
        "\\b(what|whats|what's)\\b.{0,30}\\b(on|in|at)\\b.{0,14}\\b(screen|display|monitor|desktop)\\b"
        + "|\\bwhat (do|can|could|did) you see\\b"
        + "|\\b(do|can|could) you (see|view)\\b"
        + "|\\bwhat am i (looking|seeing)\\b"
        + "|\\b(look|looks|looking|see|view) (at )?(my |the |this |that )?(screen|display|monitor|desktop)\\b"
        + "|\\blook at (this|that|it)\\b"
        + "|\\b(describe|explain|analy[sz]e|summari[sz]e|read|check|scan|review|identify|translate|solve)\\b.{0,24}\\b(screen|display|monitor|desktop|this page|this window|what you see)\\b"
        + "|\\bwhat does (it|this|that) say\\b"
        + "|\\bwhat('?s| is) (this|that) (on|in) (the |my )?(screen|window|page)\\b");

    static boolean isVisionQuestion(String text) {
        if (text == null) return false;
        String n = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 6) return false;
        // real desktop commands are handled by the planner, not by vision
        if (n.matches("^(please )?(open|close|quit|launch|start|click|double click|right click|type|press|search|play|go to|write|take a screenshot|screenshot|save).*"))
            return false;
        return VISION_RX.matcher(n).find();
    }

    /** Screenshot of the whole desktop as an RGB BufferedImage (scaled to maxW wide). */
    BufferedImage screenImage(int maxW) throws Exception {
        Rectangle vb = virtualBounds();
        BufferedImage full = new Robot().createScreenCapture(vb);
        BufferedImage rgb = new BufferedImage(
                Math.min(full.getWidth(), maxW),
                Math.max(1, (int) Math.round(full.getHeight()
                        * (double) Math.min(full.getWidth(), maxW) / full.getWidth())),
                BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(full, 0, 0, rgb.getWidth(), rgb.getHeight(), null);
        g.dispose();
        return rgb;
    }

    /** Multimodal vision call across Google AI Studio (inline_data) and OpenRouter (image_url). */
    String visionCall(Target vm, BufferedImage img, String prompt, int maxTokens, double temp) throws Exception {
        BufferedImage rgb = toRgb(img);
        ByteArrayOutputStream jb = new ByteArrayOutputStream();
        ImageIO.write(rgb, "jpg", jb);
        String b64 = Base64.getEncoder().encodeToString(jb.toByteArray());
        if (vm.google) {
            String json = "{\"contents\":[{\"parts\":["
                        + "{\"text\":" + js(prompt) + "},"
                        + "{\"inline_data\":{\"mime_type\":\"image/jpeg\",\"data\":" + js(b64) + "}}]}],"
                        + "\"generationConfig\":{\"temperature\":" + temp + ",\"maxOutputTokens\":" + maxTokens + "}}";
            String body = googlePostRaw(vm.model, "generateContent", json, 120000);
            String d = extractGeminiText(body).trim();
            if (d.isEmpty()) throw new Exception("google vision returned empty");
            return d;
        } else {
            String uri = "data:image/jpeg;base64," + b64;
            String json = "{\"model\":" + js(vm.model) + ",\"messages\":[{\"role\":\"user\",\"content\":["
                        + "{\"type\":\"text\",\"text\":" + js(prompt) + "},"
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":" + js(uri) + "}}]}],"
                        + "\"temperature\":" + temp + ",\"max_tokens\":" + maxTokens + "}";
            String body = orPostJson("/chat/completions", json, 120000);
            Object content = dig(jparse(body), "choices", 0, "message", "content");
            String d = content == null ? "" : cleanComplex(content.toString());
            if (d.isEmpty()) throw new Exception("openrouter vision returned empty");
            return d;
        }
    }

    /** Step 1: the vision model describes the current screen for this question. */
    String describeScreen(String userText) throws Exception {
        BufferedImage img = screenImage(1600);
        String prompt =
            "You are the eyes of a voice assistant. This is a screenshot of the user's computer screen right now.\n" +
            "The user asked: \"" + userText + "\"\n" +
            "Describe what you see clearly and accurately: the main app or window, the key content, and any " +
            "readable text that matters for the question. Be factual and do not guess. Max 250 words.";
        List<Target> cands = visionCandidates();
        if (cands.isEmpty()) throw new Exception("no vision model available on this key");
        StringBuilder errs = new StringBuilder();
        for (Target vm : cands) {
            try {
                String d = visionCall(vm, img, prompt, 2048, 0.2);
                if (!d.isEmpty()) {
                    log("vision (" + vm + "): " + shortStr(d));
                    return d;
                }
            } catch (Throwable t) {
                String msg = String.valueOf(t.getMessage());
                errs.append(vm).append(':').append(shortStr(msg)).append(';');
                log("vision " + vm + " failed: " + shortStr(msg));
            }
        }
        throw new Exception(errs.toString());
    }

    /** Step 2: the reply model answers using only what the vision model described. */
    String replyFromVision(String userText, String desc) throws Exception {
        boolean complex = isComplexTask(userText);
        String sys = complex
            ? REASONING_PERSONA + "\nWHAT YOU SAW:\n" + desc
            : "You are PROTON, a voice assistant. You just looked at the user's screen. What you saw is written below.\n" +
              "Answer the user's request using it, in first person (\"I can see...\"). Never mention a vision model, " +
              "a description or an image. Your reply is spoken aloud: plain natural English, max 70 words unless the " +
              "user asked to read or list something, no markdown, no emojis, no bullet points.\n\n" +
              "WHAT YOU SAW:\n" + desc;
        StringBuilder msgs = new StringBuilder();
        msgs.append("{\"role\":\"system\",\"content\":").append(js(sys)).append("}");
        synchronized (history) {
            for (ChatMsg m : history)
                msgs.append(",{\"role\":\"").append(m.role)
                    .append("\",\"content\":").append(js(m.content)).append("}");
        }
        String out = complex
                ? cleanComplex(streamDeep(msgs.toString(), 2600, 0.6))
                : cleanSpoken(completeFast(msgs.toString(), 900, 0.6));
        if (out.isEmpty()) throw new Exception("empty reply");
        return out;
    }

    String visionAnswer(String userText) {
        String desc;
        try {
            ensureDocked("screenshot", "");   // shrink so PROTON itself isn't in the screenshot
            skipLinger = true;
            Thread.sleep(380);
            desc = describeScreen(userText);
        } catch (Throwable t) {
            log("vision error: " + t);
            return "Sorry, I couldn't look at your screen right now.";
        }
        lastScreenDesc = desc;
        lastScreenTime = System.currentTimeMillis();
        try {
            return replyFromVision(userText, desc);
        } catch (Throwable t) {
            log("vision reply error: " + t);
            return desc.length() > 400 ? desc.substring(0, 400) : desc;
        }
    }

    private static BufferedImage toRgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) return src;
        BufferedImage c = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = c.createGraphics(); g.drawImage(src, 0, 0, null); g.dispose();
        return c;
    }

    static double num(Object o) { return Double.parseDouble(o.toString()); }

    /** Asks one vision model for the element's centre, in the pixel space of img. Null = not found. */
    double[] askLocate(Target vm, BufferedImage img, String desc, String hint) throws Exception {
        BufferedImage rgb = toRgb(img);
        String prompt =
            "You are a pixel-accurate UI element locator.\n" +
            "Image size: " + rgb.getWidth() + " x " + rgb.getHeight() + " pixels (origin top-left, x to the right, y downward).\n" +
            "Find: \"" + desc + "\".\n" +
            (hint == null ? "" : hint + "\n") +
            "Locate the clickable element ITSELF. For a desktop, taskbar or Start-menu icon use the icon picture, " +
            "NOT the text caption underneath it. For a button, menu item or tab use the shape that holds its label.\n" +
            "Reply with ONLY JSON: {\"found\":true,\"box\":[x1,y1,x2,y2]} where the box tightly encloses that element " +
            "in image pixels, or {\"found\":false}.";
        String content = visionCall(vm, rgb, prompt, 2048, 0.1);
        String j = extractJson(content);
        if (j == null) throw new Exception("no json");
        Object o = jparse(j);
        if (!(o instanceof Map)) throw new Exception("bad json");
        Map<?, ?> m = (Map<?, ?>) o;
        Object found = m.get("found");
        if (found instanceof Boolean && !((Boolean) found)) return null;
        Object bx = m.get("box");
        if (bx instanceof List && ((List<?>) bx).size() >= 4) {
            List<?> b = (List<?>) bx;
            double x1 = num(b.get(0)), y1 = num(b.get(1)), x2 = num(b.get(2)), y2 = num(b.get(3));
            return new double[]{(x1 + x2) / 2.0, (y1 + y2) / 2.0};
        }
        Object xo = m.get("x"), yo = m.get("y");
        if (xo == null || yo == null) throw new Exception("no coords");
        return new double[]{num(xo), num(yo)};
    }

    /** Pass 2: zoom into a 2x crop around the first guess and re-measure, so the click lands on the element's true centre. */
    int[] refineLocate(Target vm, BufferedImage full, int px, int py, String desc) throws Exception {
        int cw = Math.min(560, full.getWidth()), ch = Math.min(360, full.getHeight());
        int x0 = Math.max(0, Math.min(full.getWidth()  - cw, px - cw / 2));
        int y0 = Math.max(0, Math.min(full.getHeight() - ch, py - ch / 2));
        BufferedImage crop = full.getSubimage(x0, y0, cw, ch);
        BufferedImage up = new BufferedImage(cw * 2, ch * 2, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = up.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(crop, 0, 0, cw * 2, ch * 2, null); g.dispose();
        double[] c = askLocate(vm, up, desc, "This is a zoomed-in crop of the screen; the target is near the middle.");
        if (c == null) return null;
        int rx = x0 + (int) Math.round(c[0] / 2.0);
        int ry = y0 + (int) Math.round(c[1] / 2.0);
        if (Math.hypot(rx - px, ry - py) > 220) return null;   // disagrees wildly -> keep the first reading
        return new int[]{rx, ry};
    }

    /* ---- app memory state (see ProtonMemory) ---- */
    volatile ProtonMemory.Fg curFg;
    volatile String memKey;
    volatile BufferedImage lastShot;
    volatile Rectangle lastShotVb;
    volatile boolean lastRecalled;
    volatile int lastScrollNet;
    volatile String lastMemKey = "";
    volatile long lastMemKeyTime = 0L;

    /** Which app is being operated right now (null = Proton itself / unknown: do not learn). */
    String resolveMemKey(ProtonMemory.Fg fg) {
        String k = "";
        if (fg != null) {
            String tl = fg.title == null ? "" : fg.title.toLowerCase(Locale.ROOT);
            if (tl.contains("proton ai")) return null;
            k = ProtonMemory.keyFor(fg.proc, fg.title);
        }
        long now = System.currentTimeMillis();
        if (k.isEmpty()) {
            if (!lastMemKey.isEmpty() && now - lastMemKeyTime < 90000) k = lastMemKey;
            else if (sLastApp != null && !sLastApp.trim().isEmpty())
                k = ProtonMemory.slug(fixAppAlias(sLastApp.trim()), 40);
        }
        if (k.isEmpty() || k.equals("x")) return null;
        lastMemKey = k; lastMemKeyTime = now;
        return k;
    }

    String memDisplay(String key) {
        String a = sLastApp == null ? "" : fixAppAlias(sLastApp.trim());
        if (!a.isEmpty() && ProtonMemory.slug(a, 40).equals(key)) return a;
        if ("desktop".equals(key)) return "Windows Desktop";
        String b = key.replace('-', ' ');
        return b.isEmpty() ? key : Character.toUpperCase(b.charAt(0)) + b.substring(1);
    }

    static String shortLabel(String desc) {
        if (desc == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("'([^']{2,40})'").matcher(desc);
        if (m.find()) return m.group(1);
        String t = desc.trim().replaceFirst("(?i)^the\\s+", "");
        return t.length() > 40 ? t.substring(0, 39) + "\u2026" : t;
    }

    int[] findOnScreen(String desc) throws Exception {
        if (desc == null || desc.trim().isEmpty()) throw new Exception("no description");
        List<Target> cands = visionCandidates();
        if (cands.isEmpty()) throw new Exception("vision: no models available on this key");

        boolean toastWas = MemoryToast.suspend();
        Rectangle vb = virtualBounds();
        BufferedImage full;
        try { full = new Robot().createScreenCapture(vb); }
        finally { if (toastWas) MemoryToast.resume(); }
        lastShot = full; lastShotVb = vb; lastRecalled = false;

        // 0) The app's own accessibility tree: exact names and rectangles (Office, browsers, Settings, desktop icons ...).
        int[] viaUia = uiaLocate(desc);
        if (viaUia != null) return viaUia;

        // 1) Do I already know this app? Check the remembered spot first (one quick zoomed look).
        String mk = memKey;
        if (mk != null) {
            try {
                Map<String, Object> el = ProtonMemory.recall(mk, desc);
                if (el != null) {
                    ProtonMemory.Fg fg = curFg;
                    Rectangle win = (fg != null && fg.rect != null) ? fg.rect : vb;
                    int[] ex = ProtonMemory.expected(el, win);
                    boolean avoided = false;
                    if (ex != null) for (int[] av : avoidPts) if (Math.hypot(ex[0] - av[0], ex[1] - av[1]) < 30) avoided = true;
                    if (ex != null && !avoided && vb.contains(ex[0], ex[1])) {
                        for (Target vm : cands) {
                            try {
                                int[] ref = refineLocate(vm, full, ex[0] - vb.x, ex[1] - vb.y, desc);
                                if (ref != null) {
                                    lastRecalled = true;
                                    log("memory hit: \"" + shortLabel(desc) + "\" in " + mk);
                                    return new int[]{ref[0] + vb.x, ref[1] + vb.y};
                                }
                                break;   // not at the remembered spot -> look at the whole screen
                            } catch (Throwable t) { /* try next model */ }
                        }
                    }
                }
            } catch (Throwable t) { log("memory recall skipped: " + shortStr(String.valueOf(t.getMessage()))); }
        }

        // 2) Full-screen look (what a person does on a new GUI).
        int maxW = 1400; BufferedImage send = full;
        if (full.getWidth() > maxW) {
            int nw = maxW;
            int nh = Math.max(1, (int) Math.round(full.getHeight() * (double) maxW / full.getWidth()));
            BufferedImage tmp = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = tmp.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(full, 0, 0, nw, nh, null); g.dispose();
            send = tmp;
        }
        double sx = (double) full.getWidth()  / send.getWidth();
        double sy = (double) full.getHeight() / send.getHeight();
        String appHint = null;
        try { appHint = ProtonMemory.hint(mk); } catch (Throwable ignored) {}
        if (!avoidPts.isEmpty()) {
            StringBuilder av = new StringBuilder("Clicking these spots did NOTHING, so the target is somewhere else: ");
            for (int[] a : avoidPts)
                av.append('(').append(Math.round((a[0] - vb.x) / sx)).append(',').append(Math.round((a[1] - vb.y) / sy)).append(") ");
            appHint = (appHint == null ? "" : appHint + " ") + av.toString().trim();
        }

        StringBuilder errs = new StringBuilder();
        for (Target vm : cands) {
            try {
                double[] c = askLocate(vm, send, desc, appHint);
                if (c == null) { errs.append(vm).append(":not found;"); continue; }
                int px = (int) Math.round(c[0] * sx);
                int py = (int) Math.round(c[1] * sy);
                try {
                    int[] ref = refineLocate(vm, full, px, py, desc);
                    if (ref != null) { px = ref[0]; py = ref[1]; }
                } catch (Throwable rt) { log("refine skipped: " + shortStr(String.valueOf(rt.getMessage()))); }
                return new int[]{px + vb.x, py + vb.y};
            } catch (Throwable t) {
                String msg = String.valueOf(t.getMessage());
                errs.append(vm).append(':').append(shortStr(msg)).append(';');
            }
        }
        throw new Exception("vision failed: " + errs);
    }

    /* ============================================================
     * SEEING THE SCREEN: change / settle detection
     * ============================================================ */
    static List<Rectangle> ownWindowRects() {
        List<Rectangle> out = new ArrayList<>();
        try {
            for (Window w : Window.getWindows()) if (w.isShowing()) out.add(w.getBounds());
        } catch (Throwable ignored) {}
        return out;
    }

    /** Luma thumbnail (box-averaged). Proton's own windows are blanked so they never count as change. */
    static int[] thumb(BufferedImage full, Rectangle vb, int tw, int th) {
        int w = full.getWidth(), h = full.getHeight();
        int[] px = full.getRGB(0, 0, w, h, null, 0, w);
        int[] out = new int[tw * th];
        for (int ty = 0; ty < th; ty++) {
            int y0 = ty * h / th, y1 = Math.max(y0 + 1, (ty + 1) * h / th);
            for (int tx = 0; tx < tw; tx++) {
                int x0 = tx * w / tw, x1 = Math.max(x0 + 1, (tx + 1) * w / tw);
                long sum = 0; int cnt = 0;
                for (int y = y0; y < y1; y += 2) {
                    int row = y * w;
                    for (int x = x0; x < x1; x += 2) {
                        int p = px[row + x];
                        sum += (((p >> 16) & 255) * 3 + ((p >> 8) & 255) * 6 + (p & 255)) / 10;
                        cnt++;
                    }
                }
                out[ty * tw + tx] = cnt == 0 ? 0 : (int) (sum / cnt);
            }
        }
        for (Rectangle r : ownWindowRects()) {
            int x0 = Math.max(0, (r.x - vb.x - 2) * tw / w), x1 = Math.min(tw, (r.x - vb.x + r.width + 2) * tw / w + 1);
            int y0 = Math.max(0, (r.y - vb.y - 2) * th / h), y1 = Math.min(th, (r.y - vb.y + r.height + 2) * th / h + 1);
            for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) out[y * tw + x] = 0;
        }
        return out;
    }

    static int thumbDiff(int[] a, int[] b, int thr) {
        if (a == null || b == null || a.length != b.length) return Integer.MAX_VALUE;
        int c = 0;
        for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - b[i]) > thr) c++;
        return c;
    }

    int[] snapThumb(int tw, int th) throws Exception {
        Rectangle vb = virtualBounds();
        return thumb(new Robot().createScreenCapture(vb), vb, tw, th);
    }

    /** True once the screen stops changing (page / window finished loading). */
    boolean waitSettled(long maxMs, long minMs) throws Exception {
        long t0 = System.currentTimeMillis();
        int[] prev = snapThumb(240, 135);
        int calm = 0;
        while (System.currentTimeMillis() - t0 < maxMs) {
            abortCheck();
            Thread.sleep(300);
            int[] cur = snapThumb(240, 135);
            int d = thumbDiff(prev, cur, 14);
            prev = cur;
            if (d <= 150) calm++; else calm = 0;
            if (calm >= 2 && System.currentTimeMillis() - t0 >= minMs) return true;
        }
        return false;
    }

    /** Waits up to maxMs for ANY visible change versus `before`. */
    boolean waitChange(int[] before, long maxMs) throws Exception {
        long t0 = System.currentTimeMillis();
        while (true) {
            abortCheck();
            Thread.sleep(220);
            if (thumbDiff(before, snapThumb(480, 270), 14) > 2) return true;
            if (System.currentTimeMillis() - t0 >= maxMs) return false;
        }
    }

    /** After launching an app: wait for its window, then for its splash / start screen to settle. */
    void waitAppReady(String name) {
        try {
            long t0 = System.currentTimeMillis();
            boolean found = false;
            while (System.currentTimeMillis() - t0 < 18000) {
                abortCheck();
                if (findOpenWindow(name) != null) { found = true; break; }
                Thread.sleep(500);
            }
            Thread.sleep(found ? 1200 : 2200);
            waitSettled(found ? 15000 : 6000, 700);
        } catch (Throwable ignored) {}
    }

    void mouseClick(int kind) throws Exception {   // 1 = single, 2 = double, 3 = right
        Robot r = new Robot();
        int btn = kind == 3 ? InputEvent.BUTTON3_DOWN_MASK : InputEvent.BUTTON1_DOWN_MASK;
        int n = kind == 2 ? 2 : 1;
        for (int i = 0; i < n; i++) {
            r.mousePress(btn); Thread.sleep(50 + humanRnd.nextInt(40));
            r.mouseRelease(btn);
            if (i + 1 < n) Thread.sleep(90 + humanRnd.nextInt(60));
        }
    }

    /* ============================================================
     * UI AUTOMATION LOOKUP
     * ============================================================ */
    volatile UiaScanner.Scan uiaScanForLocate;
    final List<int[]> avoidPts = new ArrayList<>();
    static final java.util.regex.Pattern FOCUSLIKE_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(text area|text field|textbox|text box|input|search (bar|box)|editor|edit area|address bar|canvas|document|page|slide|cell|code area|source)\\b");

    int[] uiaLocate(String desc) {
        try {
            UiaScanner.Scan sc = uiaScanForLocate;
            if (sc == null || sc.els.size() < 3) return null;
            List<UiaScanner.Cand> cs = UiaScanner.rank(sc, desc, avoidPts);
            UiaScanner.Cand c = UiaScanner.confident(cs);
            UiaScanner.El el = c == null ? null : c.e;
            if (el == null) {
                List<UiaScanner.Cand> sh = new ArrayList<>();
                for (UiaScanner.Cand x : cs) if (x.score >= 0.35 && sh.size() < 25) sh.add(x);
                if (!sh.isEmpty()) el = uiaPick(desc, sc, sh);
            }
            if (el == null) return null;
            log("uia: \"" + shortLabel(desc) + "\" -> [" + el.type + "] " + el.name);
            return new int[]{el.cx(), el.cy()};
        } catch (Throwable t) { return null; }
    }

    /** Several look-alikes: let the text model choose using the description's context. */
    UiaScanner.El uiaPick(String desc, UiaScanner.Scan sc, List<UiaScanner.Cand> cands) throws Exception {
        Rectangle w = sc.win != null ? sc.win : virtualBounds();
        StringBuilder b = new StringBuilder();
        for (UiaScanner.Cand c : cands) {
            int px = (int) Math.round(100.0 * (c.e.cx() - w.x) / Math.max(1, w.width));
            int py = (int) Math.round(100.0 * (c.e.cy() - w.y) / Math.max(1, w.height));
            String nm = c.e.name.length() > 70 ? c.e.name.substring(0, 70) : c.e.name;
            b.append('[').append(c.e.idx).append("] ").append(c.e.type).append(" \"").append(nm)
             .append("\" at (").append(px).append("%,").append(py).append("%)\n");
        }
        String user = "Description of the target: " + desc + "\nWindow: " + sc.title + "\n\nElements (number, type, name, "
            + "position as % from the window's top-left):\n" + b
            + "\nWhich element is the target? Reply ONLY JSON {\"i\": <number>} or {\"i\": -1} if none is clearly the one.";
        String content = completeFast("{\"role\":\"user\",\"content\":" + js(user) + "}", 200, 0.0);
        if (content == null) return null;
        String j = extractJson(content);
        if (j == null) return null;
        Object o = jparse(j);
        if (!(o instanceof Map)) return null;
        Object iv = ((Map<?, ?>) o).get("i");
        if (iv == null) return null;
        int i = (int) Math.round(num(iv));
        for (UiaScanner.Cand c : cands) if (c.e.idx == i) return c.e;
        return null;
    }

    /* ============================================================
     * GUI AGENT: look -> decide -> act -> verify, repeat
     * ============================================================ */
    static String guiSpeech(String res, String orig) {
        if (res.startsWith("done:")) {
            String t = res.substring(5).trim();
            return t.isEmpty() ? orig : t;
        }
        if (res.startsWith("failed:")) {
            String t = res.substring(7).trim();
            if (t.length() > 160) t = t.substring(0, 160);
            return "Sorry, I couldn't finish that. " + t;
        }
        return orig;
    }

    static String sv(Object o) { return o == null ? "" : o.toString().trim(); }
    static int iv(Object o, int d) {
        try { return o == null ? d : (int) Math.round(num(o)); } catch (Exception e) { return d; }
    }

    String listElements(UiaScanner.Scan sc) {
        if (sc == null) return "";
        Rectangle w = sc.win != null ? sc.win : virtualBounds();
        StringBuilder b = new StringBuilder();
        Set<String> seen = new HashSet<>();
        int[] cap = {140, 50};
        for (int pass = 0; pass < 2; pass++) {
            int n = 0;
            for (UiaScanner.El e : sc.els) {
                boolean inter = UiaScanner.INTERACTIVE.contains(e.type);
                if ((pass == 0) != inter) continue;
                if (n >= cap[pass]) break;
                String nm = e.name.length() > 60 ? e.name.substring(0, 60) : e.name;
                if (!seen.add(e.type + "|" + nm + "|" + (e.r.x / 20) + "|" + (e.r.y / 20))) continue;
                int px = (int) Math.round(100.0 * (e.cx() - w.x) / Math.max(1, w.width));
                int py = (int) Math.round(100.0 * (e.cy() - w.y) / Math.max(1, w.height));
                b.append('[').append(e.idx).append("] ").append(e.type).append(" \"").append(nm)
                 .append("\" (").append(px).append(',').append(py).append(")\n");
                n++;
            }
        }
        return b.toString();
    }

    String visionChat(Target vm, BufferedImage img, String prompt, int maxTokens) throws Exception {
        return visionCall(vm, ProtonMemory.fit(img, 1400), prompt, maxTokens, 0.2);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> decideNext(String goal, List<String> hist, UiaScanner.Scan sc, BufferedImage full) throws Exception {
        List<Target> cands = visionCandidates();
        if (cands.isEmpty()) throw new Exception("no vision model available");
        StringBuilder p = new StringBuilder();
        p.append("You are the hands of a desktop assistant that operates apps with the mouse and keyboard.\n");
        p.append("GOAL: ").append(goal).append('\n');
        if (sc != null && !sc.title.isEmpty()) p.append("Foreground window: ").append(sc.title).append('\n');
        if (!hist.isEmpty()) {
            p.append("Actions already done (oldest first):\n");
            for (int i = Math.max(0, hist.size() - 8); i < hist.size(); i++) p.append(hist.get(i)).append('\n');
        }
        String els = listElements(sc);
        if (!els.isEmpty()) p.append("Clickable elements of this window: [number] Type \"name\" (x%,y% inside the window)\n").append(els);
        else p.append("No element list is available: describe targets instead of giving an index.\n");
        p.append("\nChoose exactly ONE next action. Reply with ONLY this JSON:\n");
        p.append("{\"action\":\"click|doubleclick|rightclick|type|hotkey|press|scroll|wait|done|fail\",");
        p.append("\"index\":-1,\"target\":\"\",\"text\":\"\",\"keys\":\"\",\"amount\":0,\"why\":\"\",\"say\":\"\"}\n");
        p.append("- click / doubleclick / rightclick: put the element's [number] in index when it is listed (best, it is exact). ");
        p.append("If it is not listed, leave index -1 and describe it in target (e.g. \"the Blank Presentation tile\").\n");
        p.append("- type: text = exactly what to enter at the current keyboard focus. Write real, complete content yourself. ");
        p.append("Click the right field first when focus is unclear.\n");
        p.append("- hotkey: keys like ctrl+n, ctrl+s, alt+f4.   press: one key like enter, tab, esc.\n");
        p.append("- scroll: amount > 0 scrolls down, < 0 up (notches).   wait: the app is still loading.\n");
        p.append("- done: ONLY when the screenshot shows the whole goal is finished; say = one short spoken sentence.\n");
        p.append("- fail: only when it is truly impossible; why = the reason.\n");
        p.append("- Start screens, template galleries and dialogs must be passed first (for example choose the blank option).\n");
        p.append("- NEVER repeat an action that had NO visible change; pick a different element or approach.\n");
        p.append("- Do the goal fully (for example create all requested slides) before saying done.");
        Exception last = null;
        for (Target vm : cands) {
            try {
                String raw = visionChat(vm, full, p.toString(), 700);
                String j = extractJson(raw);
                if (j == null) throw new Exception("no json");
                Object o = jparse(j);
                if (!(o instanceof Map)) throw new Exception("bad json");
                return (Map<String, Object>) o;
            } catch (Exception ex) {
                last = ex;
            }
        }
        throw last != null ? last : new Exception("no decision");
    }

    String doGui(String goal) throws Exception {
        if (goal == null || goal.trim().isEmpty()) return "failed: no goal";
        log("gui goal: " + goal);
        List<String> hist = new ArrayList<>();
        String prevSig = ""; int same = 0;
        long t0 = System.currentTimeMillis();
        try { if (sLastApp != null && !sLastApp.isEmpty()) focusIfOpen(sLastApp); } catch (Throwable ignored) {}
        waitSettled(6000, 300);

        for (int step = 1; step <= 22; step++) {
            abortCheck();
            if (System.currentTimeMillis() - t0 > 300000) return "failed: that is taking too long";

            UiaScanner.Scan sc = null;
            try { sc = UiaScanner.scan(0); } catch (Throwable ignored) {}
            if (sc != null && sc.title.toLowerCase(Locale.ROOT).contains("proton ai")) {   // Proton itself got focus
                try { if (sLastApp != null && !sLastApp.isEmpty()) focusIfOpen(sLastApp); } catch (Throwable ignored) {}
                waitSettled(3000, 300);
                continue;
            }
            boolean tw = MemoryToast.suspend();
            Rectangle vb = virtualBounds();
            BufferedImage full;
            try { full = new Robot().createScreenCapture(vb); }
            finally { if (tw) MemoryToast.resume(); }
            int[] before = thumb(full, vb, 480, 270);

            curFg = sc != null ? sc.toFg() : null;
            memKey = resolveMemKey(curFg);
            lastShot = full; lastShotVb = vb; lastRecalled = false; lastScrollNet = 0;

            Map<String, Object> d = decideNext(goal, hist, sc, full);
            String act = sv(d.get("action")).toLowerCase(Locale.ROOT);
            int idx = iv(d.get("index"), -1);
            String target = sv(d.get("target")), text = d.get("text") == null ? "" : d.get("text").toString();
            String keys = sv(d.get("keys")).replace(" ", ""), why = sv(d.get("why")), say = sv(d.get("say"));
            log("gui step " + step + ": " + act + (idx >= 0 ? " [" + idx + "]" : "") + (target.isEmpty() ? "" : " \"" + target + "\"")
                + (text.isEmpty() ? "" : " text(" + text.length() + ")") + (keys.isEmpty() ? "" : " " + keys)
                + (why.isEmpty() ? "" : "  // " + why));

            if (act.equals("done")) return "done: " + (say.isEmpty() ? "All done." : say);
            if (act.equals("fail")) return "failed: " + (why.isEmpty() ? "I could not do that." : why);

            String sig = act + "|" + idx + "|" + target + "|" + keys + "|" + (text.length() > 40 ? text.substring(0, 40) : text);
            same = sig.equals(prevSig) ? same + 1 : 0;
            prevSig = sig;
            if (same >= 2) return "failed: I kept repeating the same action without progress";

            String label;
            UiaScanner.El el = (sc != null && idx >= 0 && idx < sc.els.size()) ? sc.els.get(idx) : null;
            try {
                switch (act) {
                    case "click": case "doubleclick": case "rightclick": {
                        int kind = act.equals("doubleclick") ? 2 : act.equals("rightclick") ? 3 : 1;
                        if (el != null) {
                            label = act + " [" + el.type + "] \"" + el.name + "\"";
                            humanMove(el.cx(), el.cy());
                            Thread.sleep(150 + humanRnd.nextInt(120));
                            mouseClick(kind);
                            learnFromLocate(act, "the '" + el.name + "' " + el.type.toLowerCase(Locale.ROOT),
                                            new int[]{el.cx(), el.cy()});
                        } else if (!target.isEmpty()) {
                            label = act + " \"" + target + "\"";
                            String r = kind == 2 ? actFindDoubleClick(target) : kind == 3 ? actFindRightClick(target) : actFindClick(target);
                            if (r != null && r.startsWith("failed")) label += " (" + r + ")";
                        } else { hist.add((hist.size() + 1) + ". " + act + " without a target -> ignored"); continue; }
                        break;
                    }
                    case "type":
                        if (text.isEmpty()) { hist.add((hist.size() + 1) + ". type with no text -> ignored"); continue; }
                        actType(text);
                        label = "type " + text.length() + " characters";
                        break;
                    case "hotkey":
                        if (keys.isEmpty()) { hist.add((hist.size() + 1) + ". hotkey with no keys -> ignored"); continue; }
                        actHotkey(keys);
                        label = "hotkey " + keys;
                        break;
                    case "press":
                        if (keys.isEmpty()) keys = target.replace(" ", "");
                        actPress(keys);
                        label = "press " + keys;
                        break;
                    case "scroll": {
                        Rectangle w = (sc != null && sc.win != null) ? sc.win : vb;
                        humanMove(w.x + w.width / 2, w.y + w.height / 2);
                        int amt = Math.max(-25, Math.min(25, iv(d.get("amount"), 5)));
                        smoothScroll(amt);
                        label = "scroll " + amt;
                        break;
                    }
                    case "wait":
                        sleepAbortable(1500);
                        label = "wait";
                        break;
                    default:
                        hist.add((hist.size() + 1) + ". unknown action \"" + act + "\" -> ignored");
                        continue;
                }
            } catch (CompanionAbort ca) { throw ca; }
            catch (Exception ex) {
                hist.add((hist.size() + 1) + ". " + act + " failed: " + shortStr(String.valueOf(ex.getMessage())));
                continue;
            }

            waitSettled(7000, 350);
            boolean changed = thumbDiff(before, snapThumb(480, 270), 14) > 2;
            hist.add((hist.size() + 1) + ". " + label + (changed ? " -> screen changed" : " -> NO visible change"));
            UiaScanner.invalidate();
        }
        return "failed: I ran out of steps before finishing";
    }

    /** Vision lookup that also scrolls the window when the element is off-screen. */
    int[] locateWithScroll(String desc) throws Exception {
        boolean uiaPoor = lastMemKey != null && !lastMemKey.isEmpty()
                && System.currentTimeMillis() - lastMemKeyTime < 90000 && UiaScanner.isPoor(lastMemKey);
        UiaScanner.Scan usc = null;
        if (!uiaPoor) { try { usc = UiaScanner.scan(0); } catch (Throwable ignored) {} }
        uiaScanForLocate = usc;
        if (usc != null) curFg = usc.toFg();
        else { try { curFg = ProtonMemory.foreground(); } catch (Throwable t) { curFg = null; } }
        memKey = resolveMemKey(curFg);
        lastScrollNet = 0;
        int h = 0;
        try { if (memKey != null) h = ProtonMemory.recallScroll(memKey, desc); } catch (Throwable ignored) {}
        if (h == 0) h = 5;
        h = Math.max(-25, Math.min(25, h));
        Exception first = null;
        int[] scrollPlan = {0, h, -2 * h};   // none, then where it was last time (default: down), then the other way
        boolean positioned = false;
        for (int i = 0; i < scrollPlan.length; i++) {
            abortCheck();
            if (scrollPlan[i] != 0) {
                if (!positioned) {
                    Rectangle vb = virtualBounds();
                    humanMove(vb.x + vb.width / 2, vb.y + vb.height / 2);   // the wheel acts under the cursor
                    positioned = true;
                }
                smoothScroll(scrollPlan[i]);
                lastScrollNet += scrollPlan[i];
                Thread.sleep(600);
                if (!uiaPoor) { UiaScanner.invalidate(); try { uiaScanForLocate = UiaScanner.scan(0); } catch (Throwable ignored) {} }
            }
            try { return findOnScreen(desc); }
            catch (Exception ex) {
                if (first == null) first = ex;
                if (!String.valueOf(ex.getMessage()).contains("not found")) break;   // network/model error: scrolling won't help
            }
        }
        throw first != null ? first : new Exception("not found");
    }

    BufferedImage cropToWindow(BufferedImage full, Rectangle vb, Rectangle win) {
        if (win == null || vb == null) return full;
        Rectangle r = new Rectangle(win.x - vb.x, win.y - vb.y, win.width, win.height)
                .intersection(new Rectangle(0, 0, full.getWidth(), full.getHeight()));
        if (r.width < 200 || r.height < 150) return full;
        return full.getSubimage(r.x, r.y, r.width, r.height);
    }

    /** Remember what was just operated: JSON entry, marked screenshot, layout on first visit, pop-up. */
    void learnFromLocate(String action, String desc, int[] xy) {
        try {
            String key = memKey;
            BufferedImage clean = lastShot;
            Rectangle vb = lastShotVb;
            if (key == null || clean == null || vb == null) return;
            ProtonMemory.Fg fg = curFg;
            Rectangle win = (fg != null && fg.rect != null) ? fg.rect : vb;
            BufferedImage marked = ProtonMemory.annotate(clean, xy[0] - vb.x, xy[1] - vb.y, desc);
            String display = memDisplay(key);
            ProtonMemory.Learned L = ProtonMemory.record(key, display, fg == null ? "" : fg.title, action, desc,
                    win, xy[0], xy[1], lastRecalled, lastScrollNet, marked);
            if (L == null) return;
            String lbl = shortLabel(desc);
            if (L.newApp) {
                describeLayoutAsync(key, display, cropToWindow(clean, vb, win));
                MemoryToast.show("New app learned", display + " \u00B7 first look saved \u00B7 " + lbl, 0);
            } else if (L.newElement) {
                MemoryToast.show("Memory updated", display + " \u00B7 learned: " + lbl, 0);
            } else if (L.moved) {
                MemoryToast.show("Memory updated", display + " \u00B7 layout changed: " + lbl, 0);
            } else if (lastRecalled && ProtonMemory.firstRecallThisRun(key)) {
                MemoryToast.show("Recalled from memory", display + " \u00B7 I already know this app", 1);
            }
            log("memory: " + key + (L.newApp ? " [new app]" : "") + (L.newElement ? " [new element]" : "")
                    + (L.moved ? " [moved]" : "") + (lastRecalled ? " [recalled]" : "") + " -> " + lbl);
        } catch (Throwable t) { log("memory skipped: " + shortStr(String.valueOf(t.getMessage()))); }
    }

    /** First visit: look at the whole window once and store a short description of its layout. */
    void describeLayoutAsync(final String key, final String display, final BufferedImage img) {
        final List<Target> cands = new ArrayList<>(visionCandidates());
        Thread t = new Thread(() -> {
            try {
                BufferedImage fit = ProtonMemory.fit(img, 1200);
                String prompt = "This is a screenshot of the application window \"" + display + "\". "
                    + "In under 70 words describe its layout for an assistant that drives it with the mouse: "
                    + "menu bar items, toolbar buttons and WHERE they are (left / right / top / bottom), and the main panels. "
                    + "Plain text only, no markdown.";
                for (Target vm : cands) {
                    try {
                        String content = visionCall(vm, fit, prompt, 1024, 0.2);
                        String text = cleanSpoken(content);
                        if (text.length() < 20) continue;
                        if (text.length() > 700) text = text.substring(0, 700);
                        ProtonMemory.setField(key, "layout", text);
                        MemoryToast.show("Memory updated", display + " \u00B7 UI layout learned", 0);
                        return;
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
        }, "proton-mem-layout");
        t.setDaemon(true);
        t.start();
    }

    String actFindClick(String desc) throws Exception {
        if (desc == null || desc.trim().isEmpty()) return "no description";
        avoidPts.clear();
        boolean focusLike = FOCUSLIKE_RX.matcher(desc).find();
        int[] xy = locateWithScroll(desc);
        humanMove(xy[0], xy[1]);
        Thread.sleep(160 + humanRnd.nextInt(140));
        boolean changed = false;
        int tries = 0;
        while (true) {
            tries++;
            int[] before = snapThumb(480, 270);
            mouseClick(1);
            changed = waitChange(before, tries == 1 ? 1600 : 1200);
            if (changed || focusLike || tries >= 3) break;
            log("click on \"" + shortLabel(desc) + "\" had no visible effect (try " + tries + ")");
            if (tries == 1) {
                Thread.sleep(450);   // same spot again: the first click may only have activated the window
            } else {
                avoidPts.add(new int[]{xy[0], xy[1]});
                UiaScanner.invalidate();
                try {
                    xy = locateWithScroll(desc);
                    humanMove(xy[0], xy[1]);
                    Thread.sleep(180);
                } catch (Exception ex) { break; }
            }
        }
        if (changed || focusLike) {
            learnFromLocate("click", desc, xy);
            if (changed) { try { waitSettled(7000, 250); } catch (CompanionAbort ca) { throw ca; } catch (Exception ignored) {} }
        }
        return "clicked \"" + desc + "\" at " + xy[0] + "," + xy[1] + (changed || focusLike ? "" : " (no visible effect)");
    }

    String actFindDoubleClick(String desc) throws Exception {
        if (desc == null || desc.trim().isEmpty()) return "no description";
        avoidPts.clear();
        int[] xy = locateWithScroll(desc);
        humanMove(xy[0], xy[1]);
        Thread.sleep(160 + humanRnd.nextInt(140));
        int[] before = snapThumb(480, 270);
        mouseClick(2);
        boolean changed = waitChange(before, 1800);
        learnFromLocate("doubleclick", desc, xy);
        if (changed) { try { waitSettled(7000, 250); } catch (CompanionAbort ca) { throw ca; } catch (Exception ignored) {} }
        return "double-clicked \"" + desc + "\" at " + xy[0] + "," + xy[1];
    }

    String actFindRightClick(String desc) throws Exception {
        if (desc == null || desc.trim().isEmpty()) return "no description";
        avoidPts.clear();
        int[] xy = locateWithScroll(desc);
        humanMove(xy[0], xy[1]);
        Thread.sleep(160 + humanRnd.nextInt(140));
        int[] before = snapThumb(480, 270);
        mouseClick(3);
        boolean changed = waitChange(before, 1500);
        learnFromLocate("rightclick", desc, xy);
        return "right-clicked \"" + desc + "\" at " + xy[0] + "," + xy[1] + (changed ? "" : " (no visible effect)");
    }

    String actFindMove(String desc) throws Exception {
        if (desc == null || desc.trim().isEmpty()) return "no description";
        avoidPts.clear();
        int[] xy = locateWithScroll(desc);
        humanMove(xy[0], xy[1]);
        learnFromLocate("move", desc, xy);
        return "moved to \"" + desc + "\" at " + xy[0] + "," + xy[1];
    }

    byte[] synthesizeOpenRouter(String text) throws Exception {
        String json = "{\"model\":" + js(OR_TTS_MODEL) + ",\"input\":" + js(text)
                    + ",\"response_format\":\"wav\"}";
        byte[] audio = orPostBytes("/audio/speech", json, 60000);
        if (audio == null || audio.length < 44 || audio[0] == '{' || audio[0] == '[') {
            String preview = audio == null ? "null" : shortStr(new String(audio, StandardCharsets.UTF_8));
            throw new Exception("openrouter tts invalid audio: " + preview);
        }
        return audio;
    }

    private static byte[] float32ToPcm16(byte[] src, int len) {
        int usable = len - (len % 4);
        int samples = usable / 4;
        byte[] out = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            int bi = i * 4;
            float f = Float.intBitsToFloat((src[bi] & 0xFF) | ((src[bi + 1] & 0xFF) << 8)
                    | ((src[bi + 2] & 0xFF) << 16) | ((src[bi + 3] & 0xFF) << 24));
            int v = Math.round(Math.max(-1f, Math.min(1f, f)) * 32767f);
            out[i * 2] = (byte) v;
            out[i * 2 + 1] = (byte) (v >> 8);
        }
        return out;
    }

    void produceOpenRouterTtsStream(String text, TtsStream st) throws Exception {
        String voice = openrouterVoice();
        String withInst = "{\"model\":" + js(OR_TTS_MODEL)
                        + ",\"voice\":" + js(voice)
                        + ",\"instructions\":" + js("Clear, calm, natural desktop assistant.")
                        + ",\"input\":" + js(text)
                        + ",\"response_format\":\"pcm\"}";
        String plain = "{\"model\":" + js(OR_TTS_MODEL)
                     + ",\"voice\":" + js(voice)
                     + ",\"input\":" + js(text)
                     + ",\"response_format\":\"pcm\"}";
        HttpURLConnection c = null;
        int code = 0;
        String payload = withInst;
        for (int attempt = 0; attempt < 2; attempt++) {
            c = orConn("/audio/speech", 60000);
            st.conn = c;
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) {
                o.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            code = c.getResponseCode();
            if (code == 400 && attempt == 0) {
                try { readStr(c.getErrorStream()); } catch (Throwable ignored) {}
                payload = plain;
                continue;
            }
            break;
        }
        if (code >= 400) {
            throw new ApiException("openrouter", code, readStr(c.getErrorStream()));
        }

        String contentType = c.getContentType();
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json")) {
            throw new Exception("openrouter tts returned json: " + shortStr(readStr(c.getInputStream())));
        }

        float sampleRate = 24000.0f;
        int channels = 1;
        if (contentType != null) {
            java.util.regex.Matcher rm = java.util.regex.Pattern
                    .compile("(?i)(?:rate|sample_rate)\\s*=\\s*(\\d+(?:\\.\\d+)?)").matcher(contentType);
            if (rm.find()) {
                try {
                    float parsed = Float.parseFloat(rm.group(1));
                    if (parsed > 0f) sampleRate = parsed;
                } catch (NumberFormatException ignored) {}
            }
            java.util.regex.Matcher cm = java.util.regex.Pattern
                    .compile("(?i)channels\\s*=\\s*(\\d+)").matcher(contentType);
            if (cm.find()) {
                try {
                    int parsed = Integer.parseInt(cm.group(1));
                    if (parsed >= 1 && parsed <= 2) channels = parsed;
                } catch (NumberFormatException ignored) {}
            }
        }
        st.format = new AudioFormat(sampleRate, 16, channels, true, false);

        try (InputStream in = c.getInputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while (!st.closed && !speechCancelled && (n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                st.hasAudio = true;
                st.queue.offer(Arrays.copyOf(buf, n));
                if (!st.ready) st.signalReady();
            }
        }
    }

    @SuppressWarnings("unchecked")
    void produceGoogleTtsStream(String text, TtsStream st) throws Exception {
        String withVoice = "{\"contents\":[{\"parts\":[{\"text\":" + js(text) + "}]}],"
                         + "\"generationConfig\":{\"responseModalities\":[\"AUDIO\"],"
                         + "\"speechConfig\":{\"voiceConfig\":{\"prebuiltVoiceConfig\":{\"voiceName\":"
                         + js(DEFAULT_GEMINI_VOICE) + "}}}}}";
        String plain = "{\"contents\":[{\"parts\":[{\"text\":" + js(text) + "}]}],"
                     + "\"generationConfig\":{\"responseModalities\":[\"AUDIO\"]}}";
        String url = GOOGLE_BASE + "/models/" + enc(GEMINI_TTS)
                   + ":streamGenerateContent?alt=sse&key=" + enc(googleKey);
        String body = withVoice;
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            st.conn = c;
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "text/event-stream");
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            if (code == 400 && attempt == 0) {
                try { readStr(c.getErrorStream()); } catch (Throwable ignored) {}
                body = plain;
                continue;
            }
            if (code == 404) {
                try { readStr(c.getErrorStream()); } catch (Throwable ignored) {}
                break; // fall through to non-streaming generateContent
            }
            if (code >= 400) {
                throw new ApiException("google", code, readStr(c.getErrorStream()));
            }
            boolean parsedFirstFormat = false;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (!st.closed && !speechCancelled && (line = br.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith(":")) continue;
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if (data.isEmpty() || "[DONE]".equals(data)) continue;
                    try {
                        Object parts = dig(jparse(data), "candidates", 0, "content", "parts");
                        if (!(parts instanceof List)) continue;
                        for (Object po : (List<?>) parts) {
                            if (!(po instanceof Map)) continue;
                            Map<String, Object> pm = (Map<String, Object>) po;
                            Object inl = pm.get("inlineData");
                            if (inl == null) inl = pm.get("inline_data");
                            if (!(inl instanceof Map)) continue;
                            Map<String, Object> im = (Map<String, Object>) inl;
                            Object dataObj = im.get("data");
                            if (dataObj == null) continue;
                            String b64 = dataObj.toString().replaceAll("\\s+", "");
                            if (b64.isEmpty()) continue;
                            byte[] raw = Base64.getDecoder().decode(b64);
                            if (raw.length == 0) continue;
                            if (!parsedFirstFormat) {
                                parsedFirstFormat = true;
                                if (raw.length >= 44 && raw[0] == 'R' && raw[1] == 'I'
                                        && raw[2] == 'F' && raw[3] == 'F') {
                                    byte[] stripped = stripWavToPcm(raw, st);
                                    raw = stripped;
                                } else {
                                    int rate = 24000;
                                    Object mt = im.get("mimeType");
                                    if (mt == null) mt = im.get("mime_type");
                                    if (mt != null) {
                                        java.util.regex.Matcher rm = java.util.regex.Pattern
                                                .compile("(?i)rate=(\\d+)").matcher(mt.toString());
                                        if (rm.find()) {
                                            try { rate = Integer.parseInt(rm.group(1)); } catch (NumberFormatException ignored) {}
                                        }
                                    }
                                    st.format = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED,
                                            (float) rate, 16, 1, 2, (float) rate, false);
                                }
                            }
                            if (raw.length > 0) {
                                st.hasAudio = true;
                                st.queue.offer(raw);
                                if (!st.ready) st.signalReady();
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
            if (st.hasAudio) return;
            break;
        }
        // Fallback to non-streaming generateContent if SSE endpoint returned 404 or empty audio
        if (!st.closed && !speechCancelled) {
            byte[] wav = synthesizeGoogle(text);
            byte[] pcm = stripWavToPcm(wav, st);
            if (pcm.length > 0) {
                st.hasAudio = true;
                st.queue.offer(pcm);
                if (!st.ready) st.signalReady();
            }
        }
    }

    private static byte[] stripWavToPcm(byte[] w, TtsStream st) {
        if (w.length < 44 || w[0] != 'R' || w[1] != 'I' || w[2] != 'F' || w[3] != 'F') return w;
        int fmtTag = 1, ch = 1, bits = 16; long rate = 24000; int dataStart = -1; long dataLen = 0;
        int off = 12;
        while (off + 8 <= w.length) {
            String id = new String(w, off, 4, StandardCharsets.US_ASCII);
            long size = le32(w, off + 4);
            if ("fmt ".equals(id) && off + 8 + 16 <= w.length) {
                fmtTag = le16(w, off + 8);
                ch     = le16(w, off + 10);
                rate   = le32(w, off + 12);
                bits   = le16(w, off + 22);
                if (fmtTag == 0xFFFE && size >= 26 && off + 8 + 26 <= w.length) fmtTag = le16(w, off + 32);
            } else if ("data".equals(id)) {
                dataStart = off + 8;
                long avail = w.length - dataStart;
                dataLen = (size == 0 || size > avail) ? avail : size;
                break;
            }
            off += 8 + (int) Math.min(size, Integer.MAX_VALUE - 16) + (int) (size & 1);
        }
        if (dataStart < 0 || dataLen <= 0 || ch < 1 || ch > 2) return new byte[0];
        if (fmtTag == 3 && bits == 32) {
            byte[] slice = Arrays.copyOfRange(w, dataStart, dataStart + (int) dataLen);
            st.format = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, (float) rate, 16, ch, ch * 2, (float) rate, false);
            return float32ToPcm16(slice, slice.length);
        }
        int frame = ch * (bits / 8);
        st.format = new AudioFormat(bits == 8 ? AudioFormat.Encoding.PCM_UNSIGNED : AudioFormat.Encoding.PCM_SIGNED,
                (float) rate, bits, ch, frame, (float) rate, false);
        return Arrays.copyOfRange(w, dataStart, dataStart + (int) dataLen);
    }

    @SuppressWarnings("unchecked")
    byte[] synthesizeGoogle(String text) throws Exception {
        String withVoice = "{\"contents\":[{\"parts\":[{\"text\":" + js(text) + "}]}],"
                         + "\"generationConfig\":{\"responseModalities\":[\"AUDIO\"],"
                         + "\"speechConfig\":{\"voiceConfig\":{\"prebuiltVoiceConfig\":{\"voiceName\":"
                         + js(DEFAULT_GEMINI_VOICE) + "}}}}}";
        String plain = "{\"contents\":[{\"parts\":[{\"text\":" + js(text) + "}]}],"
                     + "\"generationConfig\":{\"responseModalities\":[\"AUDIO\"]}}";
        String res;
        try {
            res = googlePostRaw(GEMINI_TTS, "generateContent", withVoice, 60000);
        } catch (ApiException ex) {
            if (ex.status == 400) {
                res = googlePostRaw(GEMINI_TTS, "generateContent", plain, 60000);
            } else {
                throw ex;
            }
        }
        Object parts = dig(jparse(res), "candidates", 0, "content", "parts");
        if (!(parts instanceof List)) throw new Exception("google tts returned no audio parts");
        for (Object po : (List<?>) parts) {
            if (!(po instanceof Map)) continue;
            Map<String, Object> pm = (Map<String, Object>) po;
            Object inl = pm.get("inlineData");
            if (inl == null) inl = pm.get("inline_data");
            if (!(inl instanceof Map)) continue;
            Map<String, Object> im = (Map<String, Object>) inl;
            Object dataObj = im.get("data");
            if (dataObj == null) continue;
            String b64 = dataObj.toString().replaceAll("\\s+", "");
            if (b64.isEmpty()) continue;
            byte[] raw = Base64.getDecoder().decode(b64);
            if (raw.length >= 12 && raw[0] == 'R' && raw[1] == 'I' && raw[2] == 'F' && raw[3] == 'F') {
                return raw;
            }
            int rate = 24000;
            Object mt = im.get("mimeType");
            if (mt == null) mt = im.get("mime_type");
            if (mt != null) {
                java.util.regex.Matcher rm = java.util.regex.Pattern
                        .compile("(?i)rate=(\\d+)").matcher(mt.toString());
                if (rm.find()) {
                    try { rate = Integer.parseInt(rm.group(1)); } catch (NumberFormatException ignored) {}
                }
            }
            return toWav(raw, rate);
        }
        throw new Exception("google tts returned no inline audio");
    }

    private static int le16(byte[] b, int o) { return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8); }
    private static long le32(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8) | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }

    /** Plays a WAV by parsing the header ourselves (handles streamed/unknown data sizes and
     *  float PCM, which Java's AudioSystem/Clip rejects). Returns false if not parseable. */
    private boolean playWavRaw(byte[] w) throws Exception {
        if (w.length < 44 || w[0] != 'R' || w[1] != 'I' || w[2] != 'F' || w[3] != 'F') return false;
        int fmtTag = 1, ch = 1, bits = 16; long rate = 24000; int dataStart = -1; long dataLen = 0;
        int off = 12;
        while (off + 8 <= w.length) {
            String id = new String(w, off, 4, StandardCharsets.US_ASCII);
            long size = le32(w, off + 4);
            if (id.equals("fmt ") && off + 8 + 16 <= w.length) {
                fmtTag = le16(w, off + 8);
                ch     = le16(w, off + 10);
                rate   = le32(w, off + 12);
                bits   = le16(w, off + 22);
                if (fmtTag == 0xFFFE && size >= 26 && off + 8 + 26 <= w.length) fmtTag = le16(w, off + 32);
            } else if (id.equals("data")) {
                dataStart = off + 8;
                long avail = w.length - dataStart;
                dataLen = (size == 0 || size > avail) ? avail : size;
                break;
            }
            off += 8 + (int) Math.min(size, Integer.MAX_VALUE - 16) + (int) (size & 1);
        }
        if (dataStart < 0 || dataLen <= 0 || ch < 1 || ch > 2) return false;

        byte[] pcm; int outBits;
        if (fmtTag == 3 && bits == 32) {                       // 32-bit float -> 16-bit PCM
            int n = (int) (dataLen / 4);
            pcm = new byte[n * 2]; outBits = 16;
            for (int i = 0; i < n; i++) {
                int bi = dataStart + i * 4;
                float f = Float.intBitsToFloat((w[bi] & 0xFF) | ((w[bi + 1] & 0xFF) << 8)
                        | ((w[bi + 2] & 0xFF) << 16) | ((w[bi + 3] & 0xFF) << 24));
                int v = Math.round(Math.max(-1f, Math.min(1f, f)) * 32767f);
                pcm[i * 2] = (byte) v; pcm[i * 2 + 1] = (byte) (v >> 8);
            }
        } else if (fmtTag == 1 && (bits == 16 || bits == 8)) {
            pcm = Arrays.copyOfRange(w, dataStart, dataStart + (int) dataLen); outBits = bits;
        } else return false;

        int frame = ch * (outBits / 8);
        int usable = pcm.length - (pcm.length % frame);
        AudioFormat af = new AudioFormat(outBits == 8 ? AudioFormat.Encoding.PCM_UNSIGNED
                : AudioFormat.Encoding.PCM_SIGNED, (float) rate, outBits, ch, frame, (float) rate, false);
        SourceDataLine line = (SourceDataLine) AudioSystem.getLine(new DataLine.Info(SourceDataLine.class, af));
        line.open(af);
        activeLine = line;
        try {
            line.start();
            int pos = 0;
            while (pos < usable && !speechCancelled) {
                int n = Math.min(4096 - (4096 % frame), usable - pos);
                line.write(pcm, pos, n);
                pos += n;
            }
            if (!speechCancelled) line.drain();
        } finally {
            try { line.stop(); } catch (Throwable ignored) {}
            try { line.close(); } catch (Throwable ignored) {}
            activeLine = null;
        }
        return true;
    }

    void playWav(byte[] wav) throws Exception {
        if (speechCancelled) return;
        if (playWavRaw(wav)) return;
        AudioInputStream in = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav));
        final Clip clip = AudioSystem.getClip();
        clip.open(in);
        activeClip = clip;
        final Object lock = new Object();
        final boolean[] done = {false};
        clip.addLineListener(ev -> {
            if (ev.getType() == LineEvent.Type.STOP) {
                synchronized (lock) { done[0] = true; lock.notifyAll(); }
            }
        });
        try {
            if (!speechCancelled) {
                clip.start();
                long deadline = System.currentTimeMillis() + 30000;
                synchronized (lock) {
                    while (!done[0] && !speechCancelled
                           && System.currentTimeMillis() < deadline) lock.wait(200);
                }
            }
        } finally {
            try { clip.stop(); } catch (Throwable ignored) {}
            try { clip.close(); } catch (Throwable ignored) {}
            try { in.close(); } catch (Throwable ignored) {}
            activeClip = null;
        }
    }

    void speakNative(String text) {
        try {
            if (speechCancelled) return;
            if (isWin()) {
                String ps = "Add-Type -AssemblyName System.Speech; "
                          + "$s = New-Object System.Speech.Synthesis.SpeechSynthesizer; "
                          + "$t = [Console]::In.ReadToEnd(); $s.Speak($t);";
                Process p = new ProcessBuilder("powershell","-NoProfile","-Command",ps)
                        .redirectErrorStream(true).start();
                speechProc = p;
                OutputStream o = p.getOutputStream();
                o.write(text.getBytes(StandardCharsets.UTF_8)); o.close();
                p.waitFor(45, TimeUnit.SECONDS);
            } else if (isMac()) {
                Process p = new ProcessBuilder("say", text).start();
                speechProc = p;
                p.waitFor(45, TimeUnit.SECONDS);
            } else {
                for (String[] c : new String[][]{{"spd-say", text},{"espeak", text}}) {
                    try {
                        Process p = new ProcessBuilder(c).start();
                        speechProc = p;
                        p.waitFor(45, TimeUnit.SECONDS);
                        return;
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {
        } finally {
            speechProc = null;
        }
    }

    static class App {
        final String name, command, kind;
        App(String n, String c, String k) { name = n; command = c; kind = k; }
        public String toString() { return name; }
    }
    static class Match { App app; int score; Match(App a, int s) { app = a; score = s; } }

    static class AppIndex {
        static final List<App> apps = new ArrayList<>();
        static volatile boolean scanned = false;

        static void scan() {
            List<App> tmp = new ArrayList<>();
            try {
                if (isWin())      scanWin(tmp);
                else if (isMac()) scanMac(tmp);
                else              scanLinux(tmp);
            } catch (Throwable ignored) {}
            Map<String, App> uniq = new LinkedHashMap<>();
            for (App a : tmp) {
                String k = norm(a.name);
                if (k.isEmpty() || uniq.containsKey(k)) continue;
                uniq.put(k, a);
            }
            List<App> sorted = new ArrayList<>(uniq.values());
            sorted.sort((x, y) -> x.name.compareToIgnoreCase(y.name));
            synchronized (apps) { apps.clear(); apps.addAll(sorted); }
            scanned = true;
            System.out.println("[proton] app index ready: " + sorted.size());
        }

        static void scanWin(List<App> out) {
            try {
                ProcessBuilder pb = new ProcessBuilder("powershell","-NoProfile",
                        "-ExecutionPolicy","Bypass","-Command",
                        "$ErrorActionPreference='SilentlyContinue'; " +
                        "Get-StartApps | ForEach-Object { $_.Name + [char]9 + $_.AppID }");
                Process p = pb.start();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    long dl = System.currentTimeMillis() + 12000;
                    while ((line = r.readLine()) != null && System.currentTimeMillis() < dl) {
                        int tab = line.indexOf('\t');
                        if (tab <= 0) continue;
                        String n = line.substring(0, tab).trim();
                        String id = line.substring(tab + 1).trim();
                        if (!n.isEmpty() && !id.isEmpty()) out.add(new App(n, id, "win-appid"));
                    }
                }
                p.waitFor(2, TimeUnit.SECONDS);
            } catch (Throwable ignored) {}
            String pd = System.getenv("ProgramData");
            String ad = System.getenv("APPDATA");
            if (pd != null) {
                File r = new File(pd, "Microsoft\\Windows\\Start Menu\\Programs");
                if (r.isDirectory()) walkLnk(r, out);
            }
            if (ad != null) {
                File r = new File(ad, "Microsoft\\Windows\\Start Menu\\Programs");
                if (r.isDirectory()) walkLnk(r, out);
            }
        }

        static void walkLnk(File dir, List<App> out) {
            File[] fs = dir.listFiles(); if (fs == null) return;
            for (File f : fs) {
                if (f.isDirectory()) walkLnk(f, out);
                else if (f.getName().toLowerCase().endsWith(".lnk")) {
                    String n = f.getName().substring(0, f.getName().length() - 4).trim();
                    if (!n.isEmpty()) out.add(new App(n, f.getAbsolutePath(), "win-lnk"));
                }
            }
        }

        static void scanMac(List<App> out) {
            File[] roots = { new File("/Applications"), new File("/System/Applications"),
                             new File(System.getProperty("user.home"), "Applications") };
            for (File r : roots) {
                File[] fs = r.listFiles(); if (fs == null) continue;
                for (File f : fs) if (f.isDirectory() && f.getName().endsWith(".app")) {
                    String n = f.getName().substring(0, f.getName().length() - 4);
                    out.add(new App(n, n, "mac-app"));
                }
            }
        }

        static void scanLinux(List<App> out) {
            File[] roots = { new File("/usr/share/applications"),
                             new File("/usr/local/share/applications"),
                             new File(System.getProperty("user.home"), ".local/share/applications") };
            for (File r : roots) {
                File[] fs = r.listFiles(); if (fs == null) continue;
                for (File f : fs) {
                    if (!f.getName().endsWith(".desktop")) continue;
                    String name = null, exec = null;
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                        String l; boolean in = false;
                        while ((l = br.readLine()) != null) {
                            if (l.startsWith("[")) { in = l.trim().equals("[Desktop Entry]"); continue; }
                            if (!in) continue;
                            int eq = l.indexOf('='); if (eq < 0) continue;
                            String k = l.substring(0, eq).trim();
                            String v = l.substring(eq + 1).trim();
                            if (k.equals("Name") && name == null) name = v;
                            else if (k.equals("Exec") && exec == null) exec = v;
                        }
                    } catch (Throwable ignored) {}
                    if (name == null || exec == null) continue;
                    exec = exec.replaceAll("%[a-zA-Z]", "").trim();
                    if (!name.isEmpty() && !exec.isEmpty()) out.add(new App(name, exec, "linux-desktop"));
                }
            }
        }

        static String norm(String s) {
            if (s == null) return "";
            s = s.toLowerCase(Locale.ROOT);
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (Character.isLetterOrDigit(c)) b.append(c); else b.append(' ');
            }
            return b.toString().replaceAll("\\s+", " ").trim();
        }

        static final Map<String, String> EXPAND = new HashMap<>();
        static {
            EXPAND.put("vs code", "visual studio code");
            EXPAND.put("vscode", "visual studio code");
            EXPAND.put("chrome", "google chrome");
            EXPAND.put("edge", "microsoft edge");
            EXPAND.put("word", "microsoft word");
            EXPAND.put("excel", "microsoft excel");
            EXPAND.put("calc", "calculator");
            EXPAND.put("terminal", "command prompt");
            EXPAND.put("cmd", "command prompt");
            EXPAND.put("chatgpt", "chatgpt");
        }

        static int score(String q, String name) {
            String a = norm(q), b = norm(name);
            if (a.isEmpty() || b.isEmpty()) return 0;
            String ae = EXPAND.containsKey(a) ? EXPAND.get(a) : a;
            if (a.equals(b)) return 2000;
            if (ae.equals(b)) return 1900;
            if (a.length() >= 3 && b.contains(a)) return 1200 + a.length() * 3;
            if (ae.length() >= 3 && b.contains(ae)) return 1250 + ae.length() * 3;
            if (b.length() >= 4 && a.contains(b)) return 1000 + b.length() * 2;
            Set<String> ta = new HashSet<>(Arrays.asList(a.split(" ")));
            Set<String> tb = new HashSet<>(Arrays.asList(b.split(" ")));
            int common = 0; for (String t : ta) if (tb.contains(t)) common++;
            if (common > 0) return Math.max(1, 500 + common * 130
                    - Math.min(200, Math.abs(a.length() - b.length()) * 4));
            int d = lev(a, b), m = Math.max(a.length(), b.length());
            if (m >= 4 && d <= Math.max(2, m / 5)) return Math.max(50, 200 - d * 15);
            return 0;
        }

        static int lev(String a, String b) {
            int n = a.length(), m = b.length();
            if (n == 0) return m; if (m == 0) return n;
            int[] prev = new int[m + 1], cur = new int[m + 1];
            for (int j = 0; j <= m; j++) prev[j] = j;
            for (int i = 1; i <= n; i++) {
                cur[0] = i;
                for (int j = 1; j <= m; j++) {
                    int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                    cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                }
                int[] tmp = prev; prev = cur; cur = tmp;
            }
            return prev[m];
        }

        static Match bestMatch(String q) {
            Match m = new Match(null, 0);
            synchronized (apps) {
                for (App a : apps) {
                    int s = score(q, a.name);
                    if (s > m.score) { m.app = a; m.score = s; }
                }
            }
            return m;
        }

        static String launch(App a) {
            try {
                switch (a.kind) {
                    case "win-lnk":
                        Runtime.getRuntime().exec(new String[]{"cmd","/c","start","",a.command});
                        return "opening " + a.name;
                    case "win-appid":
                        Runtime.getRuntime().exec(new String[]{"explorer.exe","shell:AppsFolder\\" + a.command});
                        return "opening " + a.name;
                    case "mac-app":
                        Runtime.getRuntime().exec(new String[]{"open","-a",a.command});
                        return "opening " + a.name;
                    case "linux-desktop":
                        new ProcessBuilder("sh","-c",a.command + " >/dev/null 2>&1 &").start();
                        return "opening " + a.name;
                }
            } catch (Throwable t) { return "failed: " + t.getMessage(); }
            return "cannot launch";
        }

        static String open(String phrase, String sentence) {
            if (phrase == null || phrase.trim().isEmpty()) return "no app name";
            phrase = phrase.trim();
            long dl = System.currentTimeMillis() + 8000;
            while (!scanned && System.currentTimeMillis() < dl) {
                try { Thread.sleep(80); } catch (InterruptedException ie) { break; }
            }
            Match m = bestMatch(phrase);
            if (m.app != null && m.score >= 700) return launch(m.app);
            try {
                if (isWin()) Runtime.getRuntime().exec(new String[]{"cmd","/c","start","",phrase});
                else if (isMac()) Runtime.getRuntime().exec(new String[]{"open","-a",phrase});
                else new ProcessBuilder("sh","-c",phrase + " >/dev/null 2>&1 &").start();
                return "opening " + phrase;
            } catch (Throwable t) { return "could not open \"" + phrase + "\""; }
        }
    }

    static String readStr(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    static byte[] readBytes(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return b.toByteArray();
    }

    static String shortStr(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }

    static final String UESC = "\\" + "u";

    static String js(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n");  break;
                case '\r': b.append("\\r");  break;
                case '\t': b.append("\\t");  break;
                default:
                    if (c < 0x20) b.append(UESC).append(String.format("%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    static Object jparse(String s) { return new JP(s).parse(); }

    static class JP {
        final String s; int i;
        JP(String str) { s = str; }
        Object parse() { skip(); return value(); }
        void skip() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        Object value() {
            skip(); char c = s.charAt(i);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (c == 't') { i += 4; return Boolean.TRUE; }
            if (c == 'f') { i += 5; return Boolean.FALSE; }
            if (c == 'n') { i += 4; return null; }
            return number();
        }
        Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; skip();
            if (s.charAt(i) == '}') { i++; return m; }
            while (true) {
                skip(); String k = string(); skip(); i++; skip();
                m.put(k, value()); skip();
                char c = s.charAt(i++);
                if (c == '}') return m;
            }
        }
        List<Object> array() {
            List<Object> l = new ArrayList<>();
            i++; skip();
            if (s.charAt(i) == ']') { i++; return l; }
            while (true) {
                skip(); l.add(value()); skip();
                char c = s.charAt(i++);
                if (c == ']') return l;
            }
        }
        String string() {
            StringBuilder b = new StringBuilder();
            skip(); i++;
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': b.append('\n'); break;
                        case 't': b.append('\t'); break;
                        case 'r': b.append('\r'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case '/': b.append('/');  break;
                        case '\\': b.append('\\'); break;
                        case '"': b.append('"');  break;
                        case 'u':
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4; break;
                        default: b.append(e);
                    }
                } else b.append(c);
            }
        }
        Double number() {
            skip(); int st = i;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (Character.isDigit(c) || c == '-' || c == '+' || c == '.'
                        || c == 'e' || c == 'E') i++;
                else break;
            }
            return Double.valueOf(s.substring(st, i));
        }
    }

    @SuppressWarnings("unchecked")
    static Object dig(Object o, Object... path) {
        for (Object k : path) {
            if (o == null) return null;
            if (k instanceof String) {
                if (!(o instanceof Map)) return null;
                o = ((Map<String, Object>) o).get(k);
            } else {
                if (!(o instanceof List)) return null;
                List<Object> l = (List<Object>) o;
                int idx = ((Integer) k).intValue();
                o = (idx >= 0 && idx < l.size()) ? l.get(idx) : null;
            }
        }
        return o;
    }

    static String extractJson(String text) {
        if (text == null) return null;
        int start = text.indexOf('{');
        if (start < 0) return null;
        int depth = 0; boolean inStr = false, esc = false;
        for (int j = start; j < text.length(); j++) {
            char c = text.charAt(j);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') { depth--; if (depth == 0) return text.substring(start, j + 1); }
            }
        }
        return null;
    }

    Plan parsePlan(String raw) {
        String j = extractJson(raw);
        if (j == null) return null;
        try {
            Object o = jparse(j);
            if (!(o instanceof Map)) return null;
            Map<?, ?> m = (Map<?, ?>) o;
            Plan p = new Plan();
            if (m.get("speech") != null) p.speech = m.get("speech").toString();
            Object st = m.get("steps");
            if (st instanceof List) {
                for (Object so : (List<?>) st) {
                    if (!(so instanceof Map)) continue;
                    Map<?, ?> sm = (Map<?, ?>) so;
                    Step s = new Step();
                    if (sm.get("action") != null) s.action = sm.get("action").toString().toLowerCase().trim();
                    if (sm.get("target") != null) s.target = sm.get("target").toString();
                    Object w = sm.get("wait");
                    if (w instanceof Number) s.waitMs = ((Number) w).longValue();
                    if (!s.action.isEmpty()) p.steps.add(s);
                }
                if (!p.steps.isEmpty() || !p.speech.isEmpty()) return p;
            }
            Step s = new Step();
            if (m.get("action") != null) s.action = m.get("action").toString().toLowerCase().trim();
            if (m.get("target") != null) s.target = m.get("target").toString();
            if (!s.action.isEmpty()) p.steps.add(s);
            return p;
        } catch (Exception e) { return null; }
    }

    static boolean isWin() { return System.getProperty("os.name").toLowerCase().contains("win"); }
    static boolean isMac() { return System.getProperty("os.name").toLowerCase().contains("mac"); }

    static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return ""; }
    }

    static byte[] toWav(byte[] pcm, int sampleRate) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int dataLen = pcm.length;
        b.write("RIFF".getBytes());
        le32(b, 36 + dataLen);
        b.write("WAVE".getBytes());
        b.write("fmt ".getBytes());
        le32(b, 16); le16(b, 1); le16(b, 1);
        le32(b, sampleRate); le32(b, sampleRate * 2);
        le16(b, 2); le16(b, 16);
        b.write("data".getBytes());
        le32(b, dataLen);
        b.write(pcm);
        return b.toByteArray();
    }
    static void le16(OutputStream o, int v) throws IOException { o.write(v & 0xFF); o.write((v >> 8) & 0xFF); }
    static void le32(OutputStream o, int v) throws IOException {
        o.write(v & 0xFF); o.write((v >> 8) & 0xFF);
        o.write((v >> 16) & 0xFF); o.write((v >> 24) & 0xFF);
    }

    /* Kick off app scan once */
    static { new Thread(AppIndex::scan, "app-scan").start(); }
}