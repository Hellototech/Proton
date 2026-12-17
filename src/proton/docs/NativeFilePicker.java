package proton.docs;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FileDialog;
import java.awt.Font;
import java.awt.Frame;
import java.awt.GradientPaint;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.RenderingHints;
import java.awt.Window;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import javax.swing.event.PopupMenuEvent;
import javax.swing.event.PopupMenuListener;

public final class NativeFilePicker {
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    public static final String DEFAULT_FILTER =
            "All Supported (*.docx;*.xlsx;*.pptx;*.pdf;*.txt;*.md;*.csv;*.json;*.java;*.py;*.js;*.html;*.css;*.png;*.jpg)|"
            + "*.docx;*.xlsx;*.pptx;*.pdf;*.txt;*.md;*.csv;*.json;*.java;*.py;*.js;*.html;*.css;*.png;*.jpg|"
            + "Documents (*.docx;*.xlsx;*.pptx;*.pdf;*.txt;*.md)|*.docx;*.xlsx;*.pptx;*.pdf;*.txt;*.md|"
            + "Code Files (*.java;*.py;*.cpp;*.c;*.js;*.ts;*.html;*.css;*.json)|*.java;*.py;*.cpp;*.c;*.js;*.ts;*.html;*.css;*.json|"
            + "All Files (*.*)|*.*";

    public interface ThemeBridge {
        Color accent();
        Color text();
        Color text2();
        Font font(int style, float size);
    }

    public static volatile ThemeBridge themeBridge;

    private NativeFilePicker() {}

    private static Color accentColor() {
        ThemeBridge tb = themeBridge;
        return tb != null ? tb.accent() : new Color(0x38, 0xBD, 0xF8);
    }

    private static Color textColor() {
        ThemeBridge tb = themeBridge;
        return tb != null ? tb.text() : new Color(0xF8, 0xFA, 0xFC);
    }

    private static Color text2Color() {
        ThemeBridge tb = themeBridge;
        return tb != null ? tb.text2() : new Color(0x94, 0xA3, 0xB8);
    }

    private static Font uiFont(int style, float size) {
        ThemeBridge tb = themeBridge;
        if (tb != null) return tb.font(style, size);
        int rounded = Math.round(Math.max(9f, size));
        return new Font("SansSerif", style, rounded).deriveFont(Math.max(9f, size));
    }

    private static Color withAlpha(Color c, double a) {
        int alpha = Math.max(0, Math.min(255, (int) Math.round(a * 255.0)));
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), alpha);
    }

    private static Graphics2D aa(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        return g2;
    }

    /** Opens the native Windows 11 File Explorer file dialog and returns the selected file (or null). */
    public static File pickFile(Window owner) {
        List<File> list = pickFiles(owner, false, null);
        return list.isEmpty() ? null : list.get(0);
    }

    /** Opens the native Windows 11 File Explorer file dialog starting at initDir. */
    public static File pickFile(Window owner, File initDir) {
        List<File> list = pickFiles(owner, false, initDir);
        return list.isEmpty() ? null : list.get(0);
    }

    /** Opens the native Windows 11 File Explorer dialog (supports single or multi-select). */
    public static List<File> pickFiles(Window owner, boolean multiSelect, File initDir) {
        List<File> picked = new ArrayList<>();
        if (IS_WINDOWS) {
            try {
                String ps = "$ProgressPreference = 'SilentlyContinue'\r\n"
                        + "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\r\n"
                        + "Add-Type -AssemblyName System.Windows.Forms\r\n"
                        + "Add-Type -AssemblyName System.Drawing\r\n"
                        + "[System.Windows.Forms.Application]::EnableVisualStyles()\r\n"
                        + "$owner = New-Object System.Windows.Forms.Form\r\n"
                        + "$owner.FormBorderStyle = [System.Windows.Forms.FormBorderStyle]::None\r\n"
                        + "$owner.ShowInTaskbar = $false\r\n"
                        + "$owner.StartPosition = [System.Windows.Forms.FormStartPosition]::Manual\r\n"
                        + "$owner.Location = New-Object System.Drawing.Point(-32000, -32000)\r\n"
                        + "$owner.Size = New-Object System.Drawing.Size(1, 1)\r\n"
                        + "$owner.Opacity = 0\r\n"
                        + "$owner.TopMost = $true\r\n"
                        + "$dlg = New-Object System.Windows.Forms.OpenFileDialog\r\n"
                        + "$dlg.AutoUpgradeEnabled = $true\r\n"
                        + "$dlg.Multiselect = ($env:PROTON_PICK_MULTI -eq '1')\r\n"
                        + "$dlg.Title = $env:PROTON_PICK_TITLE\r\n"
                        + "if ($env:PROTON_PICK_DIR -and (Test-Path -LiteralPath $env:PROTON_PICK_DIR)) {\r\n"
                        + "    $dlg.InitialDirectory = $env:PROTON_PICK_DIR\r\n"
                        + "}\r\n"
                        + "$dlg.Filter = $env:PROTON_PICK_FILTER\r\n"
                        + "try {\r\n"
                        + "    $owner.Show()\r\n"
                        + "    $owner.Activate()\r\n"
                        + "    if ($dlg.ShowDialog($owner) -eq [System.Windows.Forms.DialogResult]::OK) {\r\n"
                        + "        foreach ($f in $dlg.FileNames) {\r\n"
                        + "            if ($f) { [Console]::WriteLine($f) }\r\n"
                        + "        }\r\n"
                        + "    }\r\n"
                        + "} finally {\r\n"
                        + "    try { $dlg.Dispose() } catch {}\r\n"
                        + "    try { $owner.Close(); $owner.Dispose() } catch {}\r\n"
                        + "}\r\n";
                String enc = Base64.getEncoder().encodeToString(ps.getBytes(StandardCharsets.UTF_16LE));
                ProcessBuilder pb = new ProcessBuilder(
                        "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-STA", "-EncodedCommand", enc);
                Map<String, String> env = pb.environment();
                env.put("PROTON_PICK_MULTI", multiSelect ? "1" : "0");
                env.put("PROTON_PICK_TITLE", multiSelect ? "Attach Files" : "Attach File");
                env.put("PROTON_PICK_DIR", (initDir != null && initDir.isDirectory())
                        ? initDir.getAbsolutePath() : System.getProperty("user.home", "."));
                env.put("PROTON_PICK_FILTER", DEFAULT_FILTER);
                Process p = pb.start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                boolean finished = p.waitFor(240, TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                    return picked;
                }
                if (p.exitValue() == 0) {
                    for (String line : out.split("\\R")) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty()) {
                            File f = new File(trimmed);
                            if (f.isFile()) picked.add(f);
                        }
                    }
                    return picked;
                }
            } catch (Throwable ignored) {}
        }
        try {
            Runnable r = () -> {
                Frame ownerFrame = owner instanceof Frame ? (Frame) owner : null;
                FileDialog fd = new FileDialog(ownerFrame, multiSelect ? "Attach Files" : "Attach File", FileDialog.LOAD);
                fd.setMultipleMode(multiSelect);
                if (initDir != null && initDir.isDirectory()) fd.setDirectory(initDir.getAbsolutePath());
                fd.setVisible(true);
                File[] chosen = fd.getFiles();
                if (chosen != null) {
                    for (File f : chosen) if (f != null && f.isFile()) picked.add(f);
                }
            };
            if (SwingUtilities.isEventDispatchThread()) r.run();
            else SwingUtilities.invokeAndWait(r);
        } catch (Throwable ignored) {}
        return picked;
    }

    /** Returns the PowerShell script that invokes COM IFileOpenDialog with FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST. */
    public static String buildFolderPickerPsScript() {
        return "$ProgressPreference = 'SilentlyContinue'\r\n"
                + "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\r\n"
                + "Add-Type -AssemblyName System.Windows.Forms\r\n"
                + "Add-Type -AssemblyName System.Drawing\r\n"
                + "[System.Windows.Forms.Application]::EnableVisualStyles()\r\n"
                + "$cs = @\"\r\n"
                + "using System;\r\n"
                + "using System.Runtime.InteropServices;\r\n"
                + "public static class ProtonComFolderDialog {\r\n"
                + "    private const uint FOS_PICKFOLDERS     = 0x00000020;\r\n"
                + "    private const uint FOS_FORCEFILESYSTEM = 0x00000040;\r\n"
                + "    private const uint FOS_PATHMUSTEXIST   = 0x00000800;\r\n"
                + "    private const uint SIGDN_FILESYSPATH   = 0x80058000;\r\n"
                + "    private const uint ERROR_CANCELLED     = 0x800704C7;\r\n"
                + "    [ComImport, Guid(\"DC1C5A9C-E88A-4dde-A5A1-60F82A20AEF7\")]\r\n"
                + "    private class FileOpenDialogRCW {}\r\n"
                + "    [ComImport, Guid(\"43826d1e-e718-42ee-bc55-a1e261c37bfe\"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]\r\n"
                + "    private interface IShellItem {\r\n"
                + "        void BindToHandler(IntPtr pbc, ref Guid bhid, ref Guid riid, out IntPtr ppv);\r\n"
                + "        void GetParent(out IShellItem ppsi);\r\n"
                + "        void GetDisplayName(uint sigdnName, [MarshalAs(UnmanagedType.LPWStr)] out string ppszName);\r\n"
                + "        void GetAttributes(uint sfgaoMask, out uint psfgaoAttribs);\r\n"
                + "        void Compare(IShellItem psi, uint hint, out int piOrder);\r\n"
                + "    }\r\n"
                + "    [ComImport, Guid(\"d57c7288-d4ad-4768-be02-9d969532d960\"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]\r\n"
                + "    private interface IFileOpenDialog {\r\n"
                + "        [PreserveSig] uint Show(IntPtr hwndParent);\r\n"
                + "        void SetFileTypes(uint cFileTypes, IntPtr rgFilterSpec);\r\n"
                + "        void SetFileTypeIndex(uint iFileType);\r\n"
                + "        void GetFileTypeIndex(out uint piFileType);\r\n"
                + "        void Advise(IntPtr pfde, out uint pdwCookie);\r\n"
                + "        void Unadvise(uint dwCookie);\r\n"
                + "        void SetOptions(uint fos);\r\n"
                + "        void GetOptions(out uint pfos);\r\n"
                + "        void SetDefaultFolder(IShellItem psi);\r\n"
                + "        void SetFolder(IShellItem psi);\r\n"
                + "        void GetFolder(out IShellItem ppsi);\r\n"
                + "        void GetCurrentSelection(out IShellItem ppsi);\r\n"
                + "        void SetFileName([MarshalAs(UnmanagedType.LPWStr)] string pszName);\r\n"
                + "        void GetFileName([MarshalAs(UnmanagedType.LPWStr)] out string pszName);\r\n"
                + "        void SetTitle([MarshalAs(UnmanagedType.LPWStr)] string pszTitle);\r\n"
                + "        void SetOkButtonLabel([MarshalAs(UnmanagedType.LPWStr)] string pszText);\r\n"
                + "        void SetFileNameLabel([MarshalAs(UnmanagedType.LPWStr)] string pszLabel);\r\n"
                + "        void GetResult(out IShellItem ppsi);\r\n"
                + "        void AddPlace(IShellItem psi, int alignment);\r\n"
                + "        void SetDefaultExtension([MarshalAs(UnmanagedType.LPWStr)] string pszDefaultExtension);\r\n"
                + "        void Close(int hr);\r\n"
                + "        void SetClientGuid(ref Guid guid);\r\n"
                + "        void ClearClientData();\r\n"
                + "        void SetFilter(IntPtr pFilter);\r\n"
                + "        void GetResults(out IntPtr ppenum);\r\n"
                + "        void GetSelectedItems(out IntPtr ppsai);\r\n"
                + "    }\r\n"
                + "    [DllImport(\"shell32.dll\", CharSet = CharSet.Unicode, PreserveSig = true)]\r\n"
                + "    private static extern int SHCreateItemFromParsingName(string pszPath, IntPtr pbc, ref Guid riid, out IShellItem ppv);\r\n"
                + "    public static string PickFolder(IntPtr ownerHwnd, string title, string initialDir) {\r\n"
                + "        IFileOpenDialog dlg = (IFileOpenDialog)new FileOpenDialogRCW();\r\n"
                + "        try {\r\n"
                + "            uint opts;\r\n"
                + "            dlg.GetOptions(out opts);\r\n"
                + "            dlg.SetOptions(opts | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST);\r\n"
                + "            if (!string.IsNullOrEmpty(title)) dlg.SetTitle(title);\r\n"
                + "            if (!string.IsNullOrEmpty(initialDir)) {\r\n"
                + "                Guid iidShellItem = new Guid(\"43826d1e-e718-42ee-bc55-a1e261c37bfe\");\r\n"
                + "                IShellItem initItem;\r\n"
                + "                if (SHCreateItemFromParsingName(initialDir, IntPtr.Zero, ref iidShellItem, out initItem) == 0 && initItem != null) {\r\n"
                + "                    dlg.SetFolder(initItem);\r\n"
                + "                    Marshal.ReleaseComObject(initItem);\r\n"
                + "                }\r\n"
                + "            }\r\n"
                + "            uint hr = dlg.Show(ownerHwnd);\r\n"
                + "            if (hr == ERROR_CANCELLED || hr != 0) return null;\r\n"
                + "            IShellItem item;\r\n"
                + "            dlg.GetResult(out item);\r\n"
                + "            if (item == null) return null;\r\n"
                + "            try {\r\n"
                + "                string path;\r\n"
                + "                item.GetDisplayName(SIGDN_FILESYSPATH, out path);\r\n"
                + "                return path;\r\n"
                + "            } finally {\r\n"
                + "                Marshal.ReleaseComObject(item);\r\n"
                + "            }\r\n"
                + "        } finally {\r\n"
                + "            Marshal.FinalReleaseComObject(dlg);\r\n"
                + "        }\r\n"
                + "    }\r\n"
                + "}\r\n"
                + "\"@\r\n"
                + "if (-not ([System.Management.Automation.PSTypeName]'ProtonComFolderDialog').Type) {\r\n"
                + "    Add-Type -TypeDefinition $cs -Language CSharp\r\n"
                + "}\r\n"
                + "$owner = New-Object System.Windows.Forms.Form\r\n"
                + "$owner.FormBorderStyle = [System.Windows.Forms.FormBorderStyle]::None\r\n"
                + "$owner.ShowInTaskbar = $false\r\n"
                + "$owner.StartPosition = [System.Windows.Forms.FormStartPosition]::Manual\r\n"
                + "$owner.Location = New-Object System.Drawing.Point(-32000, -32000)\r\n"
                + "$owner.Size = New-Object System.Drawing.Size(1, 1)\r\n"
                + "$owner.Opacity = 0\r\n"
                + "$owner.TopMost = $true\r\n"
                + "try {\r\n"
                + "    $owner.Show()\r\n"
                + "    $owner.Activate()\r\n"
                + "    $dir = if ($env:PROTON_PICK_DIR -and (Test-Path -LiteralPath $env:PROTON_PICK_DIR)) { $env:PROTON_PICK_DIR } else { $null }\r\n"
                + "    $chosen = [ProtonComFolderDialog]::PickFolder($owner.Handle, $env:PROTON_PICK_TITLE, $dir)\r\n"
                + "    if ($chosen) { [Console]::WriteLine($chosen) }\r\n"
                + "} finally {\r\n"
                + "    try { $owner.Close(); $owner.Dispose() } catch {}\r\n"
                + "}\r\n";
    }

    /** Opens the modern Windows 11 File Explorer folder picker via COM IFileOpenDialog (FOS_PICKFOLDERS). */
    public static File pickFolder(Window owner) {
        return pickFolder(owner, null);
    }

    public static File pickFolder(Window owner, File initDir) {
        if (IS_WINDOWS) {
            try {
                String ps = buildFolderPickerPsScript();
                String enc = Base64.getEncoder().encodeToString(ps.getBytes(StandardCharsets.UTF_16LE));
                ProcessBuilder pb = new ProcessBuilder(
                        "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-STA", "-EncodedCommand", enc);
                Map<String, String> env = pb.environment();
                env.put("PROTON_PICK_TITLE", "Attach Project Folder");
                env.put("PROTON_PICK_DIR", (initDir != null && initDir.isDirectory())
                        ? initDir.getAbsolutePath() : System.getProperty("user.home", "."));
                Process p = pb.start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                boolean finished = p.waitFor(240, TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                    return null;
                }
                if (p.exitValue() == 0) {
                    for (String line : out.split("\\R")) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty()) {
                            File dir = new File(trimmed);
                            if (dir.isDirectory()) return dir;
                        }
                    }
                    return null;
                }
            } catch (Throwable ignored) {}
        }
        final File[] res = new File[1];
        try {
            Runnable r = () -> {
                String prev = System.getProperty("apple.awt.fileDialogForDirectories");
                System.setProperty("apple.awt.fileDialogForDirectories", "true");
                try {
                    Frame ownerFrame = owner instanceof Frame ? (Frame) owner : null;
                    FileDialog fd = new FileDialog(ownerFrame, "Select Folder", FileDialog.LOAD);
                    if (initDir != null && initDir.isDirectory()) fd.setDirectory(initDir.getAbsolutePath());
                    fd.setVisible(true);
                    if (fd.getFile() != null) {
                        File cand = new File(fd.getDirectory(), fd.getFile());
                        if (cand.isDirectory()) res[0] = cand;
                        else if (cand.getParentFile() != null && cand.getParentFile().isDirectory()) res[0] = cand.getParentFile();
                    }
                } finally {
                    if (prev == null) System.clearProperty("apple.awt.fileDialogForDirectories");
                    else System.setProperty("apple.awt.fileDialogForDirectories", prev);
                }
            };
            if (SwingUtilities.isEventDispatchThread()) r.run();
            else SwingUtilities.invokeAndWait(r);
        } catch (Throwable ignored) {}
        return res[0];
    }

    /** Shows the dark Midnight-Graphite 2-option Attach menu anchored to anchor (runs pickers off-EDT). */
    public static void showAttachMenu(
            Window owner,
            Component anchor,
            int anchorX,
            int anchorY,
            boolean preferAbove,
            Runnable onBeforePick,
            Runnable onMenuCanceled,
            Consumer<File> onPicked,
            Runnable onPickerFinished) {
        final boolean[] launched = {false};
        JPopupMenu popup = new JPopupMenu() {
            @Override public void paint(Graphics g) {
                Graphics2D g2 = aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 12f, 12f);
                g2.setColor(new Color(14, 18, 30, 246));
                g2.fill(rr);
                g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 42), 0, h, withAlpha(accentColor(), 0.25)));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.dispose();
                super.paintChildren(g);
            }
        };
        popup.setOpaque(false);
        popup.setLightWeightPopupEnabled(true);
        popup.setBorder(new EmptyBorder(6, 6, 6, 6));

        JPanel box = new JPanel();
        box.setOpaque(false);
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        box.add(makeAttachOptionRow("Attach File...", false, () -> {
            launched[0] = true;
            popup.setVisible(false);
            if (onBeforePick != null) onBeforePick.run();
            Thread th = new Thread(() -> {
                File f = null;
                try { f = pickFile(owner); } catch (Throwable ignored) {}
                final File res = f;
                SwingUtilities.invokeLater(() -> {
                    try {
                        if (res != null && onPicked != null) onPicked.accept(res);
                    } finally {
                        if (onPickerFinished != null) onPickerFinished.run();
                    }
                });
            }, "proton-native-file-picker");
            th.setDaemon(true);
            th.start();
        }));
        box.add(Box.createVerticalStrut(3));
        box.add(makeAttachOptionRow("Attach Folder...", true, () -> {
            launched[0] = true;
            popup.setVisible(false);
            if (onBeforePick != null) onBeforePick.run();
            Thread th = new Thread(() -> {
                File dir = null;
                try { dir = pickFolder(owner); } catch (Throwable ignored) {}
                final File res = dir;
                SwingUtilities.invokeLater(() -> {
                    try {
                        if (res != null && onPicked != null) onPicked.accept(res);
                    } finally {
                        if (onPickerFinished != null) onPickerFinished.run();
                    }
                });
            }, "proton-native-folder-picker");
            th.setDaemon(true);
            th.start();
        }));
        popup.add(box);
        popup.addPopupMenuListener(new PopupMenuListener() {
            @Override public void popupMenuWillBecomeVisible(PopupMenuEvent e) {}
            @Override public void popupMenuWillBecomeInvisible(PopupMenuEvent e) {
                if (!launched[0] && onMenuCanceled != null) {
                    SwingUtilities.invokeLater(onMenuCanceled);
                }
            }
            @Override public void popupMenuCanceled(PopupMenuEvent e) {
                if (!launched[0] && onMenuCanceled != null) {
                    SwingUtilities.invokeLater(onMenuCanceled);
                }
            }
        });

        Dimension ps = popup.getPreferredSize();
        Component invoker = (anchor != null && anchor.isShowing()) ? anchor
                : (owner != null && owner.isShowing() ? owner : null);
        if (invoker == null) {
            if (onMenuCanceled != null) onMenuCanceled.run();
            return;
        }
        int showY = preferAbove ? (anchorY - ps.height - 6) : anchorY;
        if (preferAbove) {
            try {
                Point pOnScreen = invoker.getLocationOnScreen();
                if (pOnScreen.y + showY < 8) showY = anchorY + invoker.getHeight() + 6;
            } catch (Throwable ignored) {}
        }
        popup.show(invoker, anchorX, showY);
    }

    private static JButton makeAttachOptionRow(String label, boolean isFolder, Runnable onClick) {
        JButton b = new JButton(label) {
            private boolean hover = false;
            {
                setOpaque(false);
                setContentAreaFilled(false);
                setBorderPainted(false);
                setFocusPainted(false);
                setHorizontalAlignment(SwingConstants.LEFT);
                setFont(uiFont(Font.PLAIN, 12.2f));
                setForeground(textColor());
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                setBorder(new EmptyBorder(6, 30, 6, 14));
                setMaximumSize(new Dimension(210, 32));
                setPreferredSize(new Dimension(176, 32));
                addMouseListener(new MouseAdapter() {
                    @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                    @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
                });
                addActionListener(e -> onClick.run());
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = aa(g);
                int w = getWidth(), h = getHeight();
                Color acc = accentColor();
                if (hover) {
                    RoundRectangle2D rr = new RoundRectangle2D.Float(1f, 1f, w - 2f, h - 2f, 8f, 8f);
                    g2.setColor(withAlpha(acc, 0.16));
                    g2.fill(rr);
                    g2.setColor(withAlpha(acc, 0.38));
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(rr);
                }
                g2.setColor(hover ? acc : text2Color());
                g2.setStroke(new BasicStroke(1.35f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                int ix = 11, iy = h / 2 - 5;
                if (isFolder) {
                    Path2D.Float fp = new Path2D.Float();
                    fp.moveTo(ix, iy + 2);
                    fp.lineTo(ix + 4.5, iy + 2);
                    fp.lineTo(ix + 6.2, iy + 4);
                    fp.lineTo(ix + 12, iy + 4);
                    fp.lineTo(ix + 12, iy + 10);
                    fp.lineTo(ix, iy + 10);
                    fp.closePath();
                    g2.draw(fp);
                } else {
                    g2.draw(new RoundRectangle2D.Float(ix + 1.5f, iy + 0.5f, 9f, 11f, 2f, 2f));
                    g2.draw(new Line2D.Float(ix + 4f, iy + 4.5f, ix + 8f, iy + 4.5f));
                    g2.draw(new Line2D.Float(ix + 4f, iy + 7.2f, ix + 8f, iy + 7.2f));
                }
                g2.dispose();
                super.paintComponent(g);
            }
        };
        return b;
    }
}
