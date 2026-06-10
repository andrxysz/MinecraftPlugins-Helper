package dev.edminecraft.plugins.settings;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@State(name = "EdMinecraftDevSettings", storages = @Storage("ed-minecraft-dev.xml"))
public final class MinecraftDevSettings implements PersistentStateComponent<MinecraftDevSettings.SettingsState> {
    private SettingsState state = new SettingsState();

    public static MinecraftDevSettings getInstance(@NotNull Project project) {
        return project.getService(MinecraftDevSettings.class);
    }

    @Override
    public @Nullable SettingsState getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull SettingsState state) {
        this.state = state;
    }

    public static final class SettingsState {
        public String spigotJarPath = "";
        public String minecraftVersion = "1.8.9";
        public int serverPort = 25565;
        public int restartDebounceMillis = 1800;
    }
}
