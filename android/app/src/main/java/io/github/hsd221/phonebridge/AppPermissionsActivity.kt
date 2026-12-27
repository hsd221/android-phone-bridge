package io.github.hsd221.phonebridge

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import io.github.hsd221.phonebridge.ui.BridgeUi
import io.github.hsd221.phonebridge.ui.ButtonKind
import io.github.hsd221.phonebridge.ui.WidthBoundFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppPermissionsActivity : Activity() {
    private data class AppRow(val selection: CheckBox, val labels: LinearLayout, val name: TextView, val pkg: TextView, val access: TextView, val configure: Button)
    private lateinit var ui: BridgeUi
    private lateinit var prefs: BridgePrefs
    private lateinit var search: EditText
    private lateinit var summary: TextView
    private lateinit var modeButton: Button
    private var modeDialog: AlertDialog? = null
    private lateinit var catalogNote: TextView
    private lateinit var bulkButton: Button
    private lateinit var allButton: Button
    private lateinit var selectButton: Button
    private lateinit var clearButton: Button
    private lateinit var scopeNote: TextView
    private lateinit var emptyState: TextView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val selected = mutableSetOf<String>()
    private var apps = emptyList<AppEntry>()
    private var filtered = emptyList<AppEntry>()
    private var recent = emptyList<String>()
    private lateinit var policy: AccessPolicy
    private val editable get() = policy.appMode != AppMode.YOLO
    private var loaded = false
    private val adapter = object : BaseAdapter() {
        override fun getCount() = filtered.size
        override fun getItem(position: Int) = filtered[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? LinearLayout ?: ui.row().apply {
                minimumHeight = ui.dp(106); setPadding(ui.dp(8), ui.dp(12), ui.dp(12), ui.dp(12))
                val check = CheckBox(context).apply {
                    minimumHeight = ui.dp(48); minimumWidth = ui.dp(48)
                    buttonTintList = ColorStateList.valueOf(ui.accent)
                }
                addView(check, LinearLayout.LayoutParams(ui.dp(48), -2))
                val labels = ui.column().apply {
                    setOnClickListener { check.performClick() }
                    background = ui.pressSurface(android.graphics.Color.TRANSPARENT, 12)
                }
                val name = ui.text("", 16f, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
                val pkg = ui.text("", 12f, tint = ui.secondary).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
                val access = ui.text("", 13f)
                labels.addView(name); labels.addView(pkg, ui.gap(top = 5)); labels.addView(access, ui.gap(top = 6))
                addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(8) })
                val configure = ui.button(getString(R.string.app_permission), ButtonKind.SECONDARY) { }
                addView(configure, LinearLayout.LayoutParams(-2, -2))
                tag = AppRow(check, labels, name, pkg, access, configure)
            }
            val holder = row.tag as AppRow
            val app = getItem(position)
            val access = policy.appAccess(app.packageName)
            holder.name.text = app.label; holder.pkg.text = app.packageName
            holder.pkg.visibility = if (app.label == app.packageName) View.GONE else View.VISIBLE
            val description = (sourceLabels(app) + accessDescription(access)).joinToString(" · ")
            holder.access.text = description
            holder.access.setTextColor(if (access.read || access.operate) ui.success else ui.secondary)
            holder.labels.isClickable = editable
            holder.labels.importantForAccessibility = if (editable) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            holder.configure.visibility = if (editable) View.VISIBLE else View.GONE
            holder.selection.apply {
                visibility = if (editable) View.VISIBLE else View.GONE
                setOnCheckedChangeListener(null); contentDescription = getString(R.string.select_app, app.label, app.packageName, description)
                isChecked = app.packageName in selected
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(app.packageName) else selected.remove(app.packageName)
                    updateSelection()
                }
            }
            holder.configure.contentDescription = getString(R.string.configure_app, app.label, accessDescription(access))
            holder.configure.setOnClickListener { editApp(app.packageName) }
            return row
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = BridgeUi(this); prefs = BridgePrefs(this); policy = prefs.policy()
        selected.addAll(savedInstanceState?.getStringArrayList("selectedApps") ?: emptyList())
        val root = FrameLayout(this)
        val body = ui.column().apply { setPadding(ui.dp(20), ui.dp(if (ui.compact) 4 else 12), ui.dp(20), ui.dp(10)) }
        val stage = WidthBoundFrame(this, 760)
        stage.addView(body, FrameLayout.LayoutParams(-1, -1))
        root.addView(stage, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
        val enlargedText = resources.configuration.fontScale >= 1.3f
        val heading = ui.row()
        val back = ui.button(if (enlargedText) "‹" else getString(R.string.back_with_symbol), ButtonKind.QUIET) { finish() }.apply { contentDescription = getString(R.string.back) }
        heading.addView(back, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(4) })
        heading.addView(ui.text(getString(R.string.app_permissions_title), if (ui.compact || enlargedText) 20f else 24f, true), LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(ui.button(if (enlargedText) "+" else getString(R.string.add_package), ButtonKind.QUIET, R.id.add_app_package) { manualApp() }.apply { contentDescription = getString(R.string.add_package) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(8) })
        body.addView(heading, ui.gap(bottom = if (ui.compact) 2 else 14))
        search = EditText(this).apply {
            id = R.id.app_permission_search; hint = getString(R.string.search_apps); contentDescription = getString(R.string.search_apps); setSingleLine()
            textSize = 16f; setTextColor(ui.ink); setHintTextColor(ui.secondary)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = ui.shape(ui.surface, 15, ui.stroke)
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12)); minHeight = ui.dp(52)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0); true
                } else false
            }
        }
        val searchRow = ui.row()
        searchRow.addView(search, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(searchRow, ui.gap())
        // Keep one native scrolling surface. Controls flow with the list so text size and IME
        // cannot squeeze the catalog to zero height; only the common batch action stays docked.
        val listArea = FrameLayout(this).apply { background = ui.shape(ui.surface); clipToOutline = true }
        val list = ListView(this).apply {
            id = R.id.app_permission_list
            divider = android.graphics.drawable.ColorDrawable(ui.stroke); dividerHeight = ui.dp(1)
            isVerticalScrollBarEnabled = false; setHeaderDividersEnabled(false)
        }
        val controls = ui.column().apply { setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(8)) }
        modeButton = ui.addButton(controls, "", ButtonKind.SECONDARY, R.id.app_mode) { chooseMode() }
        catalogNote = ui.text("", 13f, tint = ui.secondary).apply { visibility = View.GONE }
        controls.addView(catalogNote, ui.gap(top = 4, bottom = 4, side = 2))
        val selectionRow = ui.row()
        selectButton = ui.button(getString(R.string.select_filtered), ButtonKind.QUIET, R.id.select_filtered_apps) {
            selected.addAll(filtered.map { it.packageName }); adapter.notifyDataSetChanged(); updateSelection()
        }
        clearButton = ui.button(getString(R.string.clear_selection), ButtonKind.QUIET, R.id.clear_selected_apps) {
            selected.clear(); adapter.notifyDataSetChanged(); updateSelection()
        }
        selectionRow.addView(selectButton, LinearLayout.LayoutParams(0, -2, 1f))
        selectionRow.addView(clearButton, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(selectionRow)
        summary = ui.text(getString(R.string.loading_apps), 13f, tint = ui.secondary).apply {
            id = R.id.app_permission_summary; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        controls.addView(summary, ui.gap(top = 7, bottom = 9, side = 2))
        bulkButton = ui.button(getString(R.string.batch_settings), ButtonKind.PRIMARY, R.id.batch_app_permissions) { batchActions() }
        allButton = ui.button(getString(R.string.enable_all_apps), ButtonKind.SECONDARY, R.id.grant_everything) {
            save(resources.getQuantityString(R.plurals.enable_all_apps_success_count, apps.size, apps.size)) {
                prefs.setPermissions(apps.associate { it.packageName to AppAccess(read = true, operate = true) }, tools = BridgeTools.all.toSet())
                selected.clear(); selected.addAll(apps.map { it.packageName })
            }
        }
        if (enlargedText) controls.addView(bulkButton, ui.gap(bottom = 8))
        controls.addView(allButton, ui.gap())
        scopeNote = ui.text("", 12f, tint = ui.secondary)
        controls.addView(scopeNote, ui.gap(top = 8, bottom = 12, side = 2))
        emptyState = ui.text(getString(R.string.loading_apps), 16f, tint = ui.secondary).apply {
            id = R.id.app_permission_empty
            gravity = Gravity.CENTER; setPadding(ui.dp(12), ui.dp(24), ui.dp(12), ui.dp(24))
        }
        controls.addView(emptyState, ui.gap())
        list.addHeaderView(controls, null, false)
        list.adapter = adapter
        listArea.addView(list, FrameLayout.LayoutParams(-1, -1))
        body.addView(listArea, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = ui.dp(8) })
        if (!enlargedText) body.addView(bulkButton, ui.gap(top = 10))
        ui.attach(this, root)
        search.setText(savedInstanceState?.getString("query") ?: "")
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { filterApps() }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        loadCatalog()
    }
    private fun sourceLabels(app: AppEntry) = listOfNotNull(
        if (app.recentlyDenied) getString(R.string.recently_denied) else null,
        if (app.imeLabel != null) getString(R.string.input_method) else null,
        if (app.fromShizuku) getString(R.string.shizuku_source) else null,
    )
    private fun recentDenials() = PhoneAccessibilityService.instance?.deniedApps?.snapshot().orEmpty()
    private fun loadCatalog() {
        loaded = false
        summary.setText(R.string.loading_apps)
        catalogNote.visibility = View.GONE
        updateSelection()
        scope.launch {
            try {
                val (installed, methods) = withContext(Dispatchers.IO) {
                    val visible = try { localApps() } catch (_: SecurityException) { null }
                    visible to inputMethods()
                }
                if (installed == null) {
                    catalogNote.visibility = View.VISIBLE
                    catalogNote.setText(R.string.catalog_local_unavailable)
                }
                suspend fun merge(shell: Map<String, String>) {
                    recent = recentDenials()
                    apps = withContext(Dispatchers.Default) {
                        appCatalog(installed.orEmpty(), methods, prefs.configuredPackages(), recent, shell)
                    }
                    filterApps()
                }
                merge(emptyMap())
                if (prefs.shizukuEnabled) {
                    catalogNote.visibility = View.VISIBLE
                    catalogNote.setText(R.string.catalog_shizuku_loading)
                    val shell = ShizukuSupport(applicationContext).installedApps(prefs)
                    if (shell == null) catalogNote.setText(if (installed == null) R.string.catalog_local_unavailable else R.string.catalog_shizuku_unavailable)
                    else {
                        merge(shell)
                        val added = apps.count { it.fromShizuku }
                        catalogNote.text = resources.getQuantityString(R.plurals.catalog_shizuku_added, added, added)
                    }
                }
                selected.retainAll(apps.map { it.packageName }.toSet())
                loaded = true; filterApps()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { summary.text = getString(R.string.catalog_error); emptyState.setText(R.string.catalog_load_error) }
        }
    }
    override fun onResume() {
        super.onResume(); BridgeService.activityVisible = true
        if (prefs.identity != null || prefs.pendingRevocation != null) BridgeService.start(this)
        policy = prefs.policy()
        if (loaded && recent != recentDenials()) loadCatalog()
        else if (loaded) filterApps()
    }
    override fun onPause() { BridgeService.activityVisible = false; super.onPause() }
    override fun onDestroy() { modeDialog?.dismiss(); scope.cancel(); super.onDestroy() }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList("selectedApps", ArrayList(selected)); outState.putString("query", search.text.toString())
        super.onSaveInstanceState(outState)
    }
    private fun appEntry(pkg: String): AppEntry {
        apps.firstOrNull { it.packageName == pkg }?.let { return it }
        val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }
        catch (_: PackageManager.NameNotFoundException) { pkg }
        return AppEntry(pkg, label)
    }
    private fun filterApps() {
        val query = search.text.toString().trim()
        filtered = apps.filter { app -> app.matches(query) || sourceLabels(app).any { it.contains(query, true) } }.let { matches ->
            if (policy.appMode == AppMode.BLOCKLIST) matches.sortedByDescending { it.packageName in policy.apps } else matches
        }
        emptyState.text = if (query.isBlank()) getString(R.string.empty_apps) else getString(R.string.no_matching_apps)
        emptyState.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged(); updateSelection()
    }
    private fun updateSelection() {
        if (loaded) {
            val hidden = selected.size - filtered.count { it.packageName in selected }
            summary.text = resources.getQuantityString(R.plurals.app_permission_summary_count, filtered.size, filtered.size, apps.size, selected.size,
                if (hidden > 0) getString(R.string.app_permission_hidden, hidden) else "")
        }
        modeButton.text = getString(R.string.app_mode_button, modeLabel(policy.appMode))
        modeButton.setTextColor(if (policy.appMode == AppMode.ALLOWLIST) ui.accent else ui.warning)
        val editing = if (editable) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.add_app_package).visibility = editing
        bulkButton.visibility = editing; selectButton.visibility = editing; clearButton.visibility = editing
        allButton.visibility = if (policy.appMode == AppMode.ALLOWLIST) View.VISIBLE else View.GONE
        bulkButton.text = getString(R.string.app_permission_bulk, selected.size)
        bulkButton.isEnabled = editable && loaded && selected.isNotEmpty()
        selectButton.isEnabled = editable && loaded && filtered.isNotEmpty(); clearButton.isEnabled = selected.isNotEmpty()
        allButton.isEnabled = loaded && policy.appMode == AppMode.ALLOWLIST
        scopeNote.text = when (policy.appMode) {
            AppMode.ALLOWLIST -> resources.getQuantityString(if (ui.compact) R.plurals.app_permission_scope_compact_count else R.plurals.app_permission_scope_count, apps.size, apps.size)
            AppMode.BLOCKLIST -> resources.getQuantityString(R.plurals.blocklist_note, policy.apps.size, policy.apps.size)
            AppMode.YOLO -> getString(R.string.yolo_note)
        }
        scopeNote.setTextColor(if (policy.appMode == AppMode.ALLOWLIST) ui.secondary else ui.warning)
    }
    private fun modeLabel(mode: AppMode) = getString(when (mode) {
        AppMode.ALLOWLIST -> R.string.mode_allowlist
        AppMode.BLOCKLIST -> R.string.mode_blocklist
        AppMode.YOLO -> R.string.mode_yolo
    })
    private fun chooseMode() {
        val modes = AppMode.entries - policy.appMode
        ui.showDialog(AlertDialog.Builder(this).setTitle(R.string.app_mode_title)
            .setItems(modes.map(::modeLabel).toTypedArray()) { _, index -> confirmMode(modes[index]) }
            .setNegativeButton(R.string.cancel, null).create())
    }
    private fun confirmMode(mode: AppMode) {
        val targets = selected.toSet()
        val builder = AlertDialog.Builder(this).setTitle(modeLabel(mode))
        val blockSelected = if (mode == AppMode.BLOCKLIST && targets.isNotEmpty()) {
            CheckBox(this).apply {
                id = R.id.block_selected
                text = resources.getQuantityString(R.plurals.block_selected, targets.size, targets.size)
                setTextColor(ui.ink)
                minimumHeight = ui.dp(48)
            }
        } else null
        fun switchMode(): Boolean {
            val restrictions = if (blockSelected?.isChecked == true) targets.associateWith { AppAccess() } else emptyMap()
            return save(getString(R.string.mode_saved, modeLabel(mode))) {
                prefs.setPermissions(restrictions, mode = mode)
                selected.clear()
            }
        }
        modeDialog = if (mode == AppMode.ALLOWLIST) {
            ui.showDialog(builder.setMessage(R.string.confirm_allowlist).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.switch_mode) { _, _ -> switchMode() }.create())
        } else {
            val body = ui.column()
            body.addView(ui.text(getString(if (mode == AppMode.BLOCKLIST) R.string.confirm_blocklist else R.string.confirm_yolo)))
            body.addView(ui.text(getString(R.string.mode_disclaimer), bold = true, tint = ui.warning), ui.gap(top = 16))
            blockSelected?.let { body.addView(it, ui.gap(top = 8)) }
            builder.setView(ui.scroll(body, bottom = 8).apply { isFillViewport = false })
            ui.showRiskDialog(builder, R.string.switch_mode, allowCancel = true, onConfirm = ::switchMode)
        }
        modeDialog?.setOnDismissListener { modeDialog = null }
    }
    private fun batchActions() {
        val targets = selected.toSet()
        val restrict = policy.appMode == AppMode.BLOCKLIST
        val options = if (restrict) listOf(R.string.deny_read_keep_operate, R.string.deny_operate_keep_read, R.string.deny_both, R.string.allow_both)
        else listOf(R.string.allow_read_keep_operate, R.string.allow_operate_keep_read, R.string.allow_both, R.string.deny_both)
        ui.showDialog(AlertDialog.Builder(this).setTitle(resources.getQuantityString(R.plurals.batch_title_count, targets.size, targets.size))
            .setItems(options.map { getString(it) }.toTypedArray()) { _, action ->
                save(resources.getQuantityString(R.plurals.apps_updated_count, targets.size, targets.size)) {
                    val current = prefs.policy()
                    prefs.setApps(targets.associateWith { pkg ->
                        val access = current.appAccess(pkg)
                        when (action) {
                            0 -> access.copy(read = !restrict)
                            1 -> access.copy(operate = !restrict)
                            2 -> AppAccess(!restrict, !restrict)
                            else -> AppAccess(restrict, restrict)
                        }
                    })
                }
            }.setNegativeButton(getString(R.string.cancel), null).create())
    }
    private fun manualApp() {
        val body = ui.modalBody()
        val field = ui.field(getString(R.string.package_name), getString(R.string.package_name_hint), R.id.manual_package)
        field.input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        body.addView(field)
        ui.note(body, getString(R.string.add_package_note))
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.add_package)).setView(body)
            .setNegativeButton(getString(R.string.cancel), null).setPositiveButton(getString(R.string.configure), null).create()
        ui.showDialog(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pkg = field.input.text.toString().trim()
            if (!isAppPackage(pkg) || pkg == packageName) { field.error(getString(R.string.invalid_package)); field.input.requestFocus() }
            else { dialog.dismiss(); editApp(pkg, showInSearch = true) }
        }
    }
    private fun editApp(pkg: String, showInSearch: Boolean = false) {
        val app = appEntry(pkg)
        val access = prefs.policy().appAccess(pkg)
        val body = ui.modalBody()
        body.addView(ui.text(pkg, 13f, tint = ui.secondary))
        val read = ui.toggle(getString(R.string.allow_read_screenshot), getString(R.string.read_screenshot_note), R.id.app_read) { }
        val operate = ui.toggle(getString(R.string.allow_open_operate), getString(R.string.operate_note), R.id.app_operate) { }
        read.bind(access.read); operate.bind(access.operate)
        body.addView(read); ui.divider(body); body.addView(operate)
        val dialog = AlertDialog.Builder(this).setTitle(app.label).setView(ui.scroll(body, bottom = 8).apply { isFillViewport = false })
            .setNegativeButton(getString(R.string.cancel), null).setPositiveButton(getString(R.string.save), null).create()
        ui.showDialog(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (save(getString(R.string.app_saved, app.label)) {
                prefs.setApp(pkg, AppAccess(read.toggle.isChecked, operate.toggle.isChecked))
                if (apps.none { it.packageName == pkg }) apps = apps + app
                if (showInSearch) search.setText(pkg)
            }) dialog.dismiss()
        }
    }
    private fun save(success: String, action: () -> Unit): Boolean {
        return try {
            action(); policy = prefs.policy(); filterApps()
            Toast.makeText(this, success, Toast.LENGTH_SHORT).show(); true
        } catch (error: Exception) {
            ui.showDialog(AlertDialog.Builder(this).setMessage(error.message ?: getString(R.string.save_error)).setPositiveButton(getString(R.string.acknowledge), null).create()); false
        }
    }
    private fun accessDescription(access: AppAccess) = when {
        access.read && access.operate -> getString(R.string.allow_read_operate)
        access.read -> getString(R.string.allow_read_deny_operate)
        access.operate -> getString(R.string.deny_read_allow_operate)
        else -> getString(R.string.deny_read_operate)
    }
}
