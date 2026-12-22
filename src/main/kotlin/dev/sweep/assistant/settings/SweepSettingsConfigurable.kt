package dev.sweep.assistant.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import dev.sweep.assistant.autocomplete.edit.engine.NesModelConfig
import dev.sweep.assistant.services.LocalAutocompleteServerManager
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import com.intellij.ui.TitledSeparator
import javax.swing.JRadioButton
import javax.swing.JSlider
import javax.swing.JSpinner
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel

class SweepSettingsConfigurable(
    private val project: Project,
) : Configurable {
    private val settings = SweepSettings.getInstance()

    private var enableAutocompleteCheckBox: JCheckBox? = null
    private var acceptWordOnRightArrowCheckBox: JCheckBox? = null
    private var disableConflictingPluginsCheckBox: JCheckBox? = null
    private var debounceSlider: JSlider? = null
    private var debounceValueLabel: JLabel? = null
    private var modelComboBox: JComboBox<String>? = null
    private var serverPortSpinner: JSpinner? = null
    private var llamaServerPathField: TextFieldWithBrowseButton? = null
    private var extraLlamaServerArgsField: JTextField? = null
    private var flashAttentionComboBox: JComboBox<String>? = null
    private var contextSizeSpinner: JSpinner? = null
    
    // Llama server type controls
    private var internalServerRadioButton: JRadioButton? = null
    private var externalServerRadioButton: JRadioButton? = null
    private var serverTypeButtonGroup: ButtonGroup? = null
    private var serverHostField: JTextField? = null
    private var serverConfigPanel: JPanel? = null

    override fun getDisplayName(): String = "Vulcan Sweep"

    private fun updateServerConfigControls() {
        val isInternalSelected = internalServerRadioButton?.isSelected ?: true

        // Model is always enabled
        modelComboBox?.isEnabled = isInternalSelected

        // Host is only enabled for external
        serverHostField?.isEnabled = !isInternalSelected

        // Port is always enabled
        serverPortSpinner?.isEnabled = true

        // Internal server controls (path, args, flash attention, context size)
        // are only enabled when internal is selected
        llamaServerPathField?.isEnabled = isInternalSelected
        extraLlamaServerArgsField?.isEnabled = isInternalSelected
        flashAttentionComboBox?.isEnabled = isInternalSelected
        contextSizeSpinner?.isEnabled = isInternalSelected
    }

    override fun createComponent(): JComponent {
        val panel = JPanel(BorderLayout())
        panel.border = JBUI.Borders.empty(16)

        enableAutocompleteCheckBox =
            JCheckBox("Enable inline autocomplete suggestions", settings.nextEditPredictionFlagOn)
        acceptWordOnRightArrowCheckBox =
            JCheckBox("Accept next word on Right Arrow", settings.acceptWordOnRightArrow)
        disableConflictingPluginsCheckBox =
            JCheckBox("Automatically disable conflicting autocomplete plugins", settings.disableConflictingPlugins)
        val effectiveDebounce = settings.getDebounceThresholdMs().toInt().coerceIn(10, 1000)
        debounceSlider =
            JSlider(10, 1000, effectiveDebounce).apply {
                majorTickSpacing = 100
                paintTicks = true
            }
        debounceValueLabel = JLabel("${debounceSlider!!.value} ms")
        debounceSlider!!.addChangeListener { debounceValueLabel?.text = "${debounceSlider!!.value} ms" }

        val debouncePanel =
            JPanel(BorderLayout()).apply {
                add(debounceSlider, BorderLayout.CENTER)
                add(debounceValueLabel, BorderLayout.EAST)
            }

        modelComboBox =
            JComboBox(NesModelConfig.MODELS.map { it.displayName }.toTypedArray()).apply {
                selectedItem =
                    NesModelConfig.getModel(settings.autocompleteLocalModel).displayName
            }

        // Unified port spinner for both internal and external servers
        serverPortSpinner =
            JSpinner(SpinnerNumberModel(settings.autocompleteLocalPort, 1024, 65535, 1))

        llamaServerPathField =
            TextFieldWithBrowseButton().apply {
                text = settings.llamaServerPath
                addBrowseFolderListener(
                    "Select llama-server",
                    "Path to the llama-server binary (leave empty to auto-detect)",
                    project,
                    com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFileDescriptor()
                        .withTitle("Select llama-server"),
                )
            }

        extraLlamaServerArgsField =
            JTextField(settings.extraLlamaServerArgs).apply { toolTipText = "Appended verbatim to the launch command, e.g. --threads 8" }

        flashAttentionComboBox =
            JComboBox(arrayOf("on", "auto", "off")).apply {
                selectedItem = settings.flashAttentionMode
                toolTipText = "Flash attention speeds up prompt processing; try 'auto' or 'off' if the GPU driver misbehaves"
            }

        contextSizeSpinner =
            JSpinner(SpinnerNumberModel(settings.llamaContextSize, 0, 131072, 1024)).apply {
                toolTipText = "KV context size (-c). 0 uses the llama-server default"
            }

        // Server type radio buttons
        serverTypeButtonGroup = ButtonGroup()
        internalServerRadioButton = JRadioButton("Internal", settings.serverType == "internal").apply {
            serverTypeButtonGroup?.add(this)
            addActionListener { updateServerConfigControls() }
        }
        externalServerRadioButton = JRadioButton("External", settings.serverType == "external").apply {
            serverTypeButtonGroup?.add(this)
            addActionListener { updateServerConfigControls() }
        }

        // Server host field (only enabled for external)
        serverHostField = JTextField(settings.externalServerHost).apply {
            toolTipText = "Hostname or IP address of the external llama-server"
        }

        // Create a panel for radio buttons (to be added as a labeled component)
        val serverTypePanel = JPanel(FlowLayout(FlowLayout.LEFT)).apply {
            add(internalServerRadioButton!!)
            add(externalServerRadioButton!!)
        }

        // Create a panel for server configuration
        serverConfigPanel = JPanel(BorderLayout()).apply {
            // Main form with all server controls
            val formBuilder = FormBuilder.createFormBuilder()
                .addLabeledComponent("Server type:", serverTypePanel)
                .addComponent(
                    JLabel(
                        "The model GGUF is downloaded once from Hugging Face on first start. " +
                            "Inference runs locally through llama-server.",
                    ),
                )
                .addLabeledComponent("Autocomplete model:", modelComboBox!!)
                .addLabeledComponent("Host:", serverHostField!!)
                .addLabeledComponent("Port:", serverPortSpinner!!)
                .addLabeledComponent("llama-server path:", llamaServerPathField!!)
                .addLabeledComponent("Extra llama-server arguments:", extraLlamaServerArgsField!!)
                .addLabeledComponent("Flash attention:", flashAttentionComboBox!!)
                .addLabeledComponent("Server context size:", contextSizeSpinner!!)

            add(formBuilder.panel, BorderLayout.NORTH)
        }

        val form =
            FormBuilder
                .createFormBuilder()
                .addComponent(enableAutocompleteCheckBox!!)
                .addComponent(acceptWordOnRightArrowCheckBox!!)
                .addComponent(disableConflictingPluginsCheckBox!!)
                .addLabeledComponent("Autocomplete debounce:", debouncePanel)
                .addComponent(TitledSeparator("Llama server"))
                .addComponent(serverConfigPanel!!)
                .addComponentFillVertically(JPanel(), 0)
                .panel
        form.border = BorderFactory.createEmptyBorder()

        panel.add(form, BorderLayout.NORTH)
        
        // Initialize control states
        updateServerConfigControls()
        
        return panel
    }

    override fun isModified(): Boolean =
        enableAutocompleteCheckBox?.isSelected != settings.nextEditPredictionFlagOn ||
            acceptWordOnRightArrowCheckBox?.isSelected != settings.acceptWordOnRightArrow ||
            disableConflictingPluginsCheckBox?.isSelected != settings.disableConflictingPlugins ||
            (debounceSlider?.value?.toLong() ?: settings.getDebounceThresholdMs()) != settings.getDebounceThresholdMs() ||
            selectedModelId() != settings.autocompleteLocalModel ||
            (serverPortSpinner?.value as? Int) != portForCurrentServerType() ||
            serverHostField?.text?.trim() != settings.externalServerHost ||
            llamaServerPathField?.text?.trim() != settings.llamaServerPath ||
            extraLlamaServerArgsField?.text?.trim() != settings.extraLlamaServerArgs ||
            flashAttentionComboBox?.selectedItem != settings.flashAttentionMode ||
            (contextSizeSpinner?.value as? Int) != settings.llamaContextSize ||
            (internalServerRadioButton?.isSelected == true) != (settings.serverType == "internal")

    override fun apply() {
        val wasEnabled = settings.nextEditPredictionFlagOn
        val isInternalServer = internalServerRadioButton?.isSelected == true
        val shouldRestartServer =
            (isInternalServer && (
                selectedModelId() != settings.autocompleteLocalModel ||
                (serverPortSpinner?.value as? Int) != settings.autocompleteLocalPort ||
                llamaServerPathField?.text?.trim() != settings.llamaServerPath ||
                extraLlamaServerArgsField?.text?.trim() != settings.extraLlamaServerArgs ||
                flashAttentionComboBox?.selectedItem != settings.flashAttentionMode ||
                (contextSizeSpinner?.value as? Int) != settings.llamaContextSize
            )) ||
            (!isInternalServer && (
                serverHostField?.text?.trim() != settings.externalServerHost ||
                (serverPortSpinner?.value as? Int) != settings.externalServerPort
            ))

        enableAutocompleteCheckBox?.isSelected?.let { settings.nextEditPredictionFlagOn = it }
        acceptWordOnRightArrowCheckBox?.isSelected?.let { settings.acceptWordOnRightArrow = it }
        disableConflictingPluginsCheckBox?.isSelected?.let { settings.disableConflictingPlugins = it }
        debounceSlider?.value?.toLong()?.let { settings.autocompleteDebounceMs = it }
        selectedModelId()?.let { settings.autocompleteLocalModel = it }
        
        // Save server type and port/host based on server type
        settings.serverType = if (isInternalServer) "internal" else "external"
        serverHostField?.text?.trim()?.let { settings.externalServerHost = it }
        (serverPortSpinner?.value as? Int)?.let { port ->
            if (isInternalServer) {
                settings.autocompleteLocalPort = port
            } else {
                settings.externalServerPort = port
            }
        }
        
        llamaServerPathField?.text?.trim()?.let { settings.llamaServerPath = it }
        extraLlamaServerArgsField?.text?.trim()?.let { settings.extraLlamaServerArgs = it }
        (flashAttentionComboBox?.selectedItem as? String)?.let { settings.flashAttentionMode = it }
        (contextSizeSpinner?.value as? Int)?.let { settings.llamaContextSize = it }

        if (shouldRestartServer && settings.nextEditPredictionFlagOn) {
            LocalAutocompleteServerManager.getInstance().restartServerInTerminal(project)
        } else if (!wasEnabled && settings.nextEditPredictionFlagOn && isInternalServer) {
            // Autocomplete was just enabled — start the terminal server if it is not running yet.
            ApplicationManager.getApplication().executeOnPooledThread {
                val manager = LocalAutocompleteServerManager.getInstance()
                if (!manager.isServerHealthy()) {
                    manager.startServerInTerminal(project)
                }
            }
        }
    }

    override fun reset() {
        enableAutocompleteCheckBox?.isSelected = settings.nextEditPredictionFlagOn
        acceptWordOnRightArrowCheckBox?.isSelected = settings.acceptWordOnRightArrow
        disableConflictingPluginsCheckBox?.isSelected = settings.disableConflictingPlugins
        debounceSlider?.value = settings.getDebounceThresholdMs().toInt().coerceIn(10, 1000)
        debounceValueLabel?.text = "${debounceSlider?.value ?: 0} ms"
        modelComboBox?.selectedItem = NesModelConfig.getModel(settings.autocompleteLocalModel).displayName
        
        // Reset server type controls
        internalServerRadioButton?.isSelected = settings.serverType == "internal"
        externalServerRadioButton?.isSelected = settings.serverType == "external"
        serverHostField?.text = settings.externalServerHost
        
        // Reset port spinner based on current server type
        val isInternalServer = settings.serverType == "internal"
        serverPortSpinner?.value = if (isInternalServer) {
            settings.autocompleteLocalPort
        } else {
            settings.externalServerPort
        }
        
        llamaServerPathField?.text = settings.llamaServerPath
        extraLlamaServerArgsField?.text = settings.extraLlamaServerArgs
        flashAttentionComboBox?.selectedItem = settings.flashAttentionMode
        contextSizeSpinner?.value = settings.llamaContextSize
        
        // Update control states based on server type
        updateServerConfigControls()
    }

    private fun portForCurrentServerType(): Int {
        val isInternalServer = internalServerRadioButton?.isSelected == true
        return if (isInternalServer) {
            settings.autocompleteLocalPort
        } else {
            settings.externalServerPort
        }
    }

    private fun selectedModelId(): String? {
        val displayName = modelComboBox?.selectedItem as? String ?: return null
        return NesModelConfig.MODELS.firstOrNull { it.displayName == displayName }?.id
    }
}
