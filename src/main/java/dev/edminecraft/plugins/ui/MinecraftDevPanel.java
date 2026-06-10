package dev.edminecraft.plugins.ui;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.TextFieldWithBrowseButton;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBPanel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.JBUI;
import dev.edminecraft.plugins.server.MinecraftServerService;
import dev.edminecraft.plugins.settings.MinecraftDevSettings;
import org.jetbrains.annotations.NotNull;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import javax.swing.JTextField;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.util.function.Consumer;

public final class MinecraftDevPanel extends JBPanel<MinecraftDevPanel> implements Disposable {
    private final Project project;
    private final MinecraftServerService serverService;
    private final MinecraftDevSettings settings;
    private final TextFieldWithBrowseButton spigotJarField = new TextFieldWithBrowseButton();
    private final JComboBox<String> minecraftVersionComboBox = new JComboBox<>();
    private final JSpinner portSpinner = new JSpinner(new SpinnerNumberModel(25565, 1024, 65535, 1));
    private final JSpinner debounceSpinner = new JSpinner(new SpinnerNumberModel(1800, 250, 15000, 250));
    private final JBTextArea logArea = new JBTextArea();
    private final JTextField commandField = new JBTextField();
    private final Consumer<String> logListener = this::appendLogLine;

    public MinecraftDevPanel(@NotNull Project project) {
        super(new BorderLayout(JBUI.scale(8), JBUI.scale(8)));
        this.project = project;
        this.serverService = MinecraftServerService.getInstance(project);
        this.settings = MinecraftDevSettings.getInstance(project);

        setBorder(JBUI.Borders.empty(10));
        configureBrowseFields();
        reloadMinecraftVersions();
        loadSettingsIntoForm();
        add(buildSettingsPanel(), BorderLayout.NORTH);
        add(buildConsolePanel(), BorderLayout.CENTER);
        add(buildActionsPanel(), BorderLayout.SOUTH);

        serverService.addLogListener(logListener);
    }

    @Override
    public void dispose() {
        serverService.removeLogListener(logListener);
    }

    private void configureBrowseFields() {
        FileChooserDescriptor jarDescriptor = new FileChooserDescriptor(true, false, true, true, false, false)
            .withFileFilter(file -> file.isDirectory() || isJarFile(file));
        jarDescriptor
            .withTitle("Select Spigot/Paper JAR")
            .withDescription("Select the server JAR used by the local development server.");
        spigotJarField.addBrowseFolderListener(project, jarDescriptor);
    }

    private static boolean isJarFile(@NotNull VirtualFile file) {
        return !file.isDirectory() && "jar".equalsIgnoreCase(file.getExtension());
    }

    private JPanel buildSettingsPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(JBUI.Borders.emptyBottom(8));

        addRow(panel, 0, "Server JAR", spigotJarField);
        addRow(panel, 1, "Client version", buildVersionSelector());
        addRow(panel, 2, "Server port", portSpinner);
        addRow(panel, 3, "Restart debounce", debounceSpinner);

        return panel;
    }

    private JComponent buildVersionSelector() {
        JPanel panel = new JPanel(new BorderLayout(JBUI.scale(6), 0));
        JButton refreshButton = new JButton("Refresh");
        refreshButton.addActionListener(event -> reloadMinecraftVersions());
        panel.add(minecraftVersionComboBox, BorderLayout.CENTER);
        panel.add(refreshButton, BorderLayout.EAST);
        return panel;
    }

    private JComponent buildConsolePanel() {
        JPanel panel = new JPanel(new BorderLayout(JBUI.scale(6), JBUI.scale(6)));
        logArea.setEditable(false);
        logArea.setRows(14);
        logArea.setLineWrap(true);
        logArea.setWrapStyleWord(true);

        JPanel commandPanel = new JPanel(new BorderLayout(JBUI.scale(6), 0));
        JButton sendButton = new JButton("Send");
        sendButton.addActionListener(event -> sendConsoleCommand());
        commandField.addActionListener(event -> sendConsoleCommand());
        commandPanel.add(commandField, BorderLayout.CENTER);
        commandPanel.add(sendButton, BorderLayout.EAST);

        panel.add(new JBScrollPane(logArea), BorderLayout.CENTER);
        panel.add(commandPanel, BorderLayout.SOUTH);
        return panel;
    }

    private JPanel buildActionsPanel() {
        JPanel panel = new JPanel(new FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0));
        panel.setBorder(JBUI.Borders.emptyTop(8));

        JButton startButton = new JButton("Start");
        startButton.addActionListener(event -> {
            saveSettingsFromForm();
            serverService.startServer();
        });

        JButton stopButton = new JButton("Stop");
        stopButton.addActionListener(event -> serverService.stopServer());

        JButton restartButton = new JButton("Restart");
        restartButton.addActionListener(event -> {
            saveSettingsFromForm();
            serverService.restartServer("manual restart");
        });

        JButton launchClientButton = new JButton("Run Client");
        launchClientButton.addActionListener(event -> {
            saveSettingsFromForm();
            serverService.launchMinecraftClient();
        });

        JButton openFolderButton = new JButton("Server folder");
        openFolderButton.addActionListener(event -> serverService.openServerFolder());

        JButton saveButton = new JButton("Save");
        saveButton.addActionListener(event -> saveSettingsFromForm());

        panel.add(startButton);
        panel.add(stopButton);
        panel.add(restartButton);
        panel.add(launchClientButton);
        panel.add(openFolderButton);
        panel.add(saveButton);

        return panel;
    }

    private void addRow(@NotNull JPanel panel, int row, @NotNull String label, @NotNull JComponent component) {
        GridBagConstraints labelConstraints = new GridBagConstraints();
        labelConstraints.gridx = 0;
        labelConstraints.gridy = row;
        labelConstraints.anchor = GridBagConstraints.WEST;
        labelConstraints.insets = new Insets(0, 0, JBUI.scale(6), JBUI.scale(8));

        GridBagConstraints componentConstraints = new GridBagConstraints();
        componentConstraints.gridx = 1;
        componentConstraints.gridy = row;
        componentConstraints.weightx = 1.0;
        componentConstraints.fill = GridBagConstraints.HORIZONTAL;
        componentConstraints.insets = new Insets(0, 0, JBUI.scale(6), 0);

        panel.add(new JBLabel(label), labelConstraints);
        panel.add(component, componentConstraints);
    }

    private void loadSettingsIntoForm() {
        MinecraftDevSettings.SettingsState state = settings.getState();
        if (state == null) {
            return;
        }
        spigotJarField.setText(state.spigotJarPath);
        selectMinecraftVersion(state.minecraftVersion);
        portSpinner.setValue(state.serverPort);
        debounceSpinner.setValue(state.restartDebounceMillis);
    }

    private void saveSettingsFromForm() {
        MinecraftDevSettings.SettingsState state = settings.getState();
        if (state == null) {
            return;
        }
        state.spigotJarPath = spigotJarField.getText().trim();
        Object selectedVersion = minecraftVersionComboBox.getSelectedItem();
        state.minecraftVersion = selectedVersion == null ? "1.8.9" : selectedVersion.toString();
        state.serverPort = ((Number) portSpinner.getValue()).intValue();
        state.restartDebounceMillis = ((Number) debounceSpinner.getValue()).intValue();
        appendLogLine("Settings saved.");
    }

    private void sendConsoleCommand() {
        String command = commandField.getText().trim();
        if (command.isEmpty()) {
            return;
        }
        commandField.setText("");
        serverService.sendServerCommand(command);
    }

    private void reloadMinecraftVersions() {
        Object selectedItem = minecraftVersionComboBox.getSelectedItem();
        String selectedVersion = selectedItem == null ? currentConfiguredVersion() : selectedItem.toString();
        minecraftVersionComboBox.removeAllItems();
        for (String version : serverService.listInstalledMinecraftVersions()) {
            minecraftVersionComboBox.addItem(version);
        }
        selectMinecraftVersion(selectedVersion);
    }

    private void selectMinecraftVersion(@NotNull String version) {
        boolean found = false;
        for (int index = 0; index < minecraftVersionComboBox.getItemCount(); index++) {
            if (version.equals(minecraftVersionComboBox.getItemAt(index))) {
                found = true;
                break;
            }
        }
        if (!found) {
            minecraftVersionComboBox.addItem(version);
        }
        minecraftVersionComboBox.setSelectedItem(version);
    }

    private String currentConfiguredVersion() {
        MinecraftDevSettings.SettingsState state = settings.getState();
        if (state == null || state.minecraftVersion == null || state.minecraftVersion.isBlank()) {
            return "1.8.9";
        }
        return state.minecraftVersion;
    }

    private void appendLogLine(@NotNull String line) {
        ApplicationManager.getApplication().invokeLater(() -> {
            logArea.append(line);
            logArea.append(System.lineSeparator());
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });
    }
}
