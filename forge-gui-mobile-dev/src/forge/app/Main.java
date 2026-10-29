package forge.app;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Graphics;
import forge.Forge;
import forge.gamemodes.match.LotusDuel;
import forge.gui.FThreads;
import forge.interfaces.IDeviceAdapter;
import forge.util.*;
import org.apache.commons.lang3.tuple.Pair;
import org.jupnp.UpnpServiceConfiguration;
import org.lwjgl.glfw.GLFW;

import javax.imageio.ImageIO;
import java.awt.Desktop;
import java.awt.SplashScreen;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Date;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

public class Main {
    private static final String versionString = BuildInfo.getVersionString();
    public static void main(String[] args) {
        // Lotus Ledger: a duel boots the Classic UI the normal way and then starts the match.
        if (LotusDuel.isDuel(args)) {
            if (!LotusDuel.parse(args)) {
                System.exit(2);
            }
            System.setProperty("forge.selector", "Classic");
            // Forge's classes touch Gdx.graphics when they load, so every check runs on the Gdx thread.
            final Thread waiter = new Thread(() -> {
                final AtomicBoolean started = new AtomicBoolean(false);
                while (!started.get()) {
                    try {
                        Thread.sleep(500);
                    } catch (final InterruptedException ignored) {
                    }
                    if (Gdx.app == null || Gdx.graphics == null) {
                        continue;
                    }
                    Gdx.app.postRunnable(() -> {
                        // HomeScreen must not be touched before the skin is loaded; the current screen is only set once it is.
                        if (!started.get() && Forge.afterDBloaded && Forge.safeToClose && Forge.getCurrentScreen() != null) {
                            started.set(true);
                            new Thread(() -> {
                                try {
                                    Thread.sleep(2000); // let the opening transition finish
                                } catch (final InterruptedException ignored) {
                                }
                                LotusDuel.start(() -> FThreads.invokeInEdtNowOrLater(() -> Forge.exit(true)));
                            }, "lotus-duel-start").start();
                        }
                    });
                }
            }, "lotus-duel");
            waiter.setDaemon(true);
            waiter.start();
        }
        if (!OperatingSystem.isWindows()) {
            /* Prevents crash on non Windows OS before creating the LWJGL3 window.
               It seems it defeats the purpose of having a splash image since
               this is an indicator if the LWJGL3 has booted up succesfully. */
            closeSplash();
        }
        new GameLauncher(versionString, args);
    }
    public static void closeSplash() {
        try {
            Optional.ofNullable(SplashScreen.getSplashScreen()).ifPresent(SplashScreen::close);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
    public static class DesktopAdapter implements IDeviceAdapter {
        private final String switchOrientationFile;

        DesktopAdapter(String switchOrientationFile0) {
            switchOrientationFile = switchOrientationFile0;
        }

        //just assume desktop always connected to wifi
        @Override
        public boolean isConnectedToInternet() {
            return true;
        }

        @Override
        public boolean isConnectedToWifi() {
            return true;
        }

        @Override
        public String getDownloadsDir() {
            return System.getProperty("user.home") + "/Downloads/";
        }

        @Override
        public String getVersionString() {
            return versionString;
        }

        @Override
        public String getLatestChanges(String commitsAtom, Date buildDateOriginal, Date max) {
            return RSSReader.getCommitLog(commitsAtom, buildDateOriginal, max);
        }

        @Override
        public String getReleaseTag(String releaseAtom) {
            return RSSReader.getLatestReleaseTag(releaseAtom);
        }

        @Override
        public boolean openFile(String filename) {
            try {
                File installer = new File(filename);
                if (installer.exists()) {
                    if (filename.endsWith(".jar")) {
                        installer.setExecutable(true, false);
                        Desktop.getDesktop().open(installer);
                    } else {
                        Desktop.getDesktop().open(installer.getParentFile());
                    }
                }
                return true;
            } catch (IOException e) {
                e.printStackTrace();
            }
            return false;
        }

        @Override
        public void restart() {
            if (RestartUtil.prepareForRestart()) {
                // Calls dispose()
                Gdx.app.exit();
                // Commented out System.exit(0) since the thread are set to daemon so the game will gracefully exit
                // while disposing assets. Non daemon threads and System.exit(0) will cause the exit code -1073740791 (0xC0000409)
                //System.exit(0);
            }
        }

        @Override
        public void exit() {
            // Calls dispose()
            Gdx.app.exit();
            // Commented out System.exit(0) since the thread are set to daemon so the game will gracefully exit
            // while disposing assets. Non daemon threads and System.exit(0) will cause the exit code -1073740791 (0xC0000409)
            //System.exit(0);
        }

        @Override
        public void closeSplashScreen() {
            closeSplash();
        }

        @Override
        public boolean isTablet() {
            return true; //treat desktop the same as a tablet
        }

        @Override
        public void setLandscapeMode(boolean landscapeMode) {
            //create file to indicate that landscape mode should be used
            if (landscapeMode) {
                FileUtil.writeFile(switchOrientationFile, "1");
            } else {
                FileUtil.deleteFile(switchOrientationFile);
            }
        }

        @Override
        public void preventSystemSleep(boolean preventSleep) {
            OperatingSystem.preventSystemSleep(preventSleep);
        }

        @Override
        public void convertToJPEG(InputStream input, OutputStream output) throws IOException {
            BufferedImage image = ImageIO.read(input);
            ImageIO.write(image, "jpg", output);
        }

        @Override
        public void convertToPNG(InputStream input, OutputStream output) throws IOException {
            BufferedImage image = ImageIO.read(input);
            ImageIO.write(image, "png", output);
        }

        @Override
        public Pair<Integer, Integer> getRealScreenSize(boolean real) {
            return Pair.of(Gdx.graphics.getWidth(), Gdx.graphics.getHeight());
        }

        @Override
        public ArrayList<String> getGamepads() {
            return new ArrayList<>();
        }

        @Override
        public UpnpServiceConfiguration getUpnpPlatformService() {
            // shouldn't be reached
            return null;
        }

        @Override
        public boolean needFileAccess() {
            return false;
        }

        @Override
        public void requestFileAcces() {

        }

        @Override
        public void setMouseConfined(boolean confined) {
            if (!(Gdx.graphics instanceof Lwjgl3Graphics)) {
                return;
            }
            long handle = ((Lwjgl3Graphics) Gdx.graphics).getWindow().getWindowHandle();
            GLFW.glfwSetInputMode(handle, GLFW.GLFW_CURSOR,
                    confined ? GLFW.GLFW_CURSOR_CAPTURED : GLFW.GLFW_CURSOR_NORMAL);
        }
    }
}
