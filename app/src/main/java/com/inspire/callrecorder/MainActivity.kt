package com.inspire.callrecorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.inspire.callrecorder.Prefs.clearLogin
import com.inspire.callrecorder.Prefs.fetchLiveLocation
import com.inspire.callrecorder.Prefs.fullName
import com.inspire.callrecorder.Prefs.isActive
import com.inspire.callrecorder.Prefs.isLoggedIn
import com.inspire.callrecorder.Prefs.setActive
import com.inspire.callrecorder.Prefs.lastConfirmDate
import com.inspire.callrecorder.Prefs.loginNumber
import com.inspire.callrecorder.Prefs.profileUrl
import com.inspire.callrecorder.Prefs.roleToDisplay
import com.inspire.callrecorder.Prefs.saveLogin
import com.inspire.callrecorder.Prefs.savedNumberFor
import com.inspire.callrecorder.Prefs.selectedSimSubId
import com.inspire.callrecorder.Prefs.setSavedNumberFor
import com.inspire.callrecorder.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    private var inGate = false
    private var autoRequested = false
    private var editingSubId: Int? = null

    /** Numbers we've already auto-looked-up this session, to avoid re-popping the modal. */
    private val autoAttempted = HashSet<String>()

    private val io = Executors.newSingleThreadExecutor()

    // Gate batch — NO location here. Location is only requested later, and only for users whose
    // CRM profile has fetch_live_location = true.
    private val runtimePerms: Array<String> = buildList {
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.READ_CALL_LOG)
        add(Manifest.permission.READ_PHONE_NUMBERS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
    }.toTypedArray()

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refresh() }

    // Location is requested on its own, after login, only when tracking is required.
    private val locationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (isActive() && fetchLiveLocation() && locationPermGranted()) {
            if (!locationOn()) promptLocationOn() else { CallMonitorService.pingNow(this); maybePromptPrecise() }
        }
    }

    private val connectivityCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread { updateOffline(false) }
        // A lost network doesn't mean we're offline — during a mobile<->WiFi handover the old
        // network is lost while the new one is already up. Re-check instead of assuming offline.
        override fun onLost(network: Network) = runOnUiThread { updateOffline(!isOnline()) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
            runOnUiThread {
                updateOffline(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.rowPhone.ivIcon.setImageResource(R.drawable.ic_phone)
        b.rowPhone.tvLabel.setText(R.string.perm_phone)
        b.rowFiles.ivIcon.setImageResource(R.drawable.ic_folder)
        b.rowFiles.tvLabel.setText(R.string.perm_files)
        b.rowBattery.ivIcon.setImageResource(R.drawable.ic_battery)
        b.rowBattery.tvLabel.setText(R.string.perm_battery)

        b.rowPhone.root.setOnClickListener { requestPhonePerms() }
        b.rowFiles.root.setOnClickListener { requestAllFiles() }
        b.rowBattery.root.setOnClickListener { requestBattery() }
        b.btnStart.setOnClickListener { if (allGranted()) showMain() }
        b.swActive.setOnCheckedChangeListener { _, checked -> onToggleChanged(checked) }
    }

    override fun onResume() {
        super.onResume()
        registerConnectivity()
        refresh()
    }

    override fun onPause() {
        super.onPause()
        try {
            getSystemService(ConnectivityManager::class.java)
                .unregisterNetworkCallback(connectivityCallback)
        } catch (e: Exception) { /* not registered */ }
    }

    // ---- permission checks ----------------------------------------------------

    private fun hasPhonePerms(): Boolean = listOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_PHONE_NUMBERS
    ).all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun hasFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(
            this, Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

    private fun locationPermGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun locationOn(): Boolean {
        val lm = getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ||
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
    }

    private fun hasBattery(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    // Location is intentionally NOT part of the gate — it's requested after login, only if needed.
    private fun allGranted() = hasPhonePerms() && hasFiles() && hasBattery()

    // ---- gate actions ---------------------------------------------------------

    private fun requestPhonePerms() = permLauncher.launch(runtimePerms)

    private fun requestAllFiles() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) return
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                        .setData(Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            permLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
        }
    }

    /** Called when a tracking user goes Active — asks for location only now, only if required. */
    private fun ensureLocationForTracking() {
        if (!fetchLiveLocation()) return
        when {
            !locationPermGranted() -> locationLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION
                )
            )
            !locationOn() -> promptLocationOn()
            else -> maybePromptPrecise()
        }
    }

    private fun promptLocationOn() {
        try {
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        } catch (e: Exception) { /* ignore */ }
    }

    @SuppressLint("BatteryLife")
    private fun requestBattery() {
        if (hasBattery()) return
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    // ---- refresh / screen switching ------------------------------------------

    private fun refresh() {
        setStatus(b.rowPhone.tvStatus, hasPhonePerms())
        setStatus(b.rowFiles.tvStatus, hasFiles())
        setStatus(b.rowBattery.tvStatus, hasBattery())

        if (!allGranted()) {
            inGate = true
            showGate()
        } else if (inGate) {
            // just finished granting in the gate -> wait for the Start Working tap
            showGateGranted()
        } else {
            showMain()
        }
    }

    private fun showGate() {
        b.mainScroll.visibility = View.GONE
        b.gateScroll.visibility = View.VISIBLE
        setStartEnabled(false)
        if (!autoRequested) {
            autoRequested = true
            if (!hasPhonePerms()) requestPhonePerms()
        }
    }

    private fun showGateGranted() {
        b.mainScroll.visibility = View.GONE
        b.gateScroll.visibility = View.VISIBLE
        setStartEnabled(true)
    }

    private fun showMain() {
        inGate = false
        b.gateScroll.visibility = View.GONE
        b.mainScroll.visibility = View.VISIBLE
        // If the user left it Active (e.g. after a reboot/relaunch), make sure the service is up.
        if (isActive()) CallMonitorService.start(this)
        renderSims()
        refreshLoginUi()
        updateToggleUi()
        updateOffline(!isOnline())   // now that the main screen is visible, reflect real state
    }

    // ---- Active / Inactive master switch --------------------------------------

    private var suppressToggle = false
    private var lookupInProgress = false

    private fun setLoading(loading: Boolean) {
        lookupInProgress = loading
        b.loading.visibility = if (loading) View.VISIBLE else View.GONE
        b.simContainer.alpha = if (loading) 0.4f else 1f
        if (loading) {
            suppressToggle = true
            b.swActive.isEnabled = false
            suppressToggle = false
        } else {
            updateToggleUi()   // restores the switch enabled-state based on the selection
        }
    }

    /** The switch may only be turned on when the *currently selected* SIM is the registered,
     *  confirmed one — so a second, non-CRM SIM can never activate tracking. */
    private fun canGoActive(): Boolean =
        isLoggedIn() && loginNumber().isNotBlank() && loginNumber() == selectedNumber()

    private fun selectedNumber(): String {
        val sim = SimManager.effectiveSim(this, selectedSimSubId) ?: return ""
        return SimManager.ownNumber(this, sim.subscriptionId)?.let { normalizeNumber(it) } ?: ""
    }

    private fun onToggleChanged(checked: Boolean) {
        if (suppressToggle) return
        if (checked) {
            if (canGoActive()) goActive() else revertSwitch()
        } else {
            goInactive()
        }
    }

    private fun revertSwitch() {
        suppressToggle = true
        b.swActive.isChecked = false
        suppressToggle = false
    }

    private fun goActive() {
        setActive(true)
        CallMonitorService.start(this)
        if (fetchLiveLocation()) {
            ensureLocationForTracking()
            if (locationPermGranted() && locationOn()) CallMonitorService.pingNow(this)
        }
        updateToggleUi()
    }

    private fun goInactive() {
        setActive(false)
        stopService(Intent(this, CallMonitorService::class.java))
        updateToggleUi()
    }

    private fun updateToggleUi() {
        val can = canGoActive()

        // Selecting a SIM that isn't the registered CRM user must switch everything off.
        if (isActive() && !can) { goInactive(); return }

        val active = isActive()

        suppressToggle = true
        b.swActive.isEnabled = can
        b.swActive.isChecked = active
        suppressToggle = false

        if (active) {
            b.tvActive.setText(R.string.active_short)
            b.tvActive.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            b.tvActive.setText(R.string.inactive_short)
            b.tvActive.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        }

        b.tvHint.text = getString(
            when {
                !can -> R.string.toggle_login_first
                active -> R.string.toggle_hint_active
                else -> R.string.toggle_hint_inactive
            }
        )
        b.tvHint.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
    }

    /** Android 12+: coarse granted but fine denied => OS caps everything to approximate. */
    private fun isApproximateOnly(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED

    private var precisePromptShown = false
    private fun maybePromptPrecise() {
        if (precisePromptShown || !isApproximateOnly()) return
        precisePromptShown = true
        AlertDialog.Builder(this)
            .setTitle(R.string.precise_title)
            .setMessage(R.string.precise_msg)
            .setPositiveButton(R.string.precise_open) { d, _ ->
                try {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.parse("package:$packageName"))
                    )
                } catch (e: Exception) { /* ignore */ }
                d.dismiss()
            }
            .setNegativeButton(R.string.later) { d, _ -> d.dismiss() }
            .show()
    }

    private fun setStartEnabled(enabled: Boolean) {
        b.btnStart.isEnabled = enabled
        b.btnStart.alpha = if (enabled) 1f else 0.45f
    }

    private fun setStatus(tv: TextView, ok: Boolean) {
        tv.text = if (ok) "✓" else "○"
        tv.setTextColor(ContextCompat.getColor(this, if (ok) R.color.success else R.color.text_muted))
    }

    // ---- connectivity banner --------------------------------------------------

    private fun registerConnectivity() {
        val cm = getSystemService(ConnectivityManager::class.java)
        try {
            cm.registerDefaultNetworkCallback(connectivityCallback)
        } catch (e: Exception) { /* already registered */ }
        updateOffline(!isOnline())
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true // fail-open
        return try {
            // Prefer the active network, then fall back to any network that has internet.
            val active = cm.activeNetwork
            if (active != null &&
                cm.getNetworkCapabilities(active)
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            ) return true
            cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            }
        } catch (e: Exception) {
            true // if we can't tell, don't nag the user with a false "offline"
        }
    }

    private fun updateOffline(offline: Boolean) {
        // The banner is about live location, so only surface it to users who are actually tracked.
        val show = offline && fetchLiveLocation() && b.mainScroll.visibility == View.VISIBLE
        b.offlineBanner.visibility = if (show) View.VISIBLE else View.GONE
    }

    // ---- login / identity -----------------------------------------------------

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun confirmedToday(number: String): Boolean =
        isLoggedIn() && loginNumber() == number && lastConfirmDate() == today()

    private fun refreshLoginUi() {
        // permanent salesperson bar from whatever we last saved
        if (isLoggedIn() && fullName().isNotBlank()) {
            b.profileBar.visibility = View.VISIBLE
            b.tvProfileName.text = fullName()
            b.tvProfileRole.text = roleToDisplay()
            ImageLoader.load(profileUrl(), b.ivProfile, R.drawable.ic_person)
        } else {
            b.profileBar.visibility = View.GONE
        }

        val sim = SimManager.effectiveSim(this, selectedSimSubId) ?: return
        val number = SimManager.ownNumber(this, sim.subscriptionId)?.let { normalizeNumber(it) } ?: ""
        if (number.length < 10) return

        if (confirmedToday(number)) {
            if (isActive() && fetchLiveLocation())
                CallMonitorService.pingNow(this)   // fresh location right after opening
            updateToggleUi()
            return
        }
        if (autoAttempted.add(number)) startLookup(number)
    }

    private fun startLookup(number: String) {
        val n = normalizeNumber(number)
        if (n.length < 10 || lookupInProgress) return
        setLoading(true)
        b.tvHint.text = getString(R.string.checking)
        io.execute {
            val info = Api.userExists(n)
            runOnUiThread {
                setLoading(false)
                b.tvHint.text = getString(R.string.monitoring_bg)
                when {
                    info == null -> toastLike(R.string.lookup_failed)
                    !info.exists -> {
                        // If the number that just failed is our own logged-in one, we've been
                        // de-registered: log out and stop so the switch can't stay enabled.
                        if (loginNumber() == n) {
                            clearLogin()
                            stopService(Intent(this, CallMonitorService::class.java))
                            refreshLoginUi()
                            updateToggleUi()
                        }
                        toastLike(R.string.not_registered)
                    }
                    else -> showConfirmDialog(info, n)
                }
            }
        }
    }

    private fun toastLike(res: Int) {
        b.tvHint.text = getString(res)
        b.tvHint.setTextColor(ContextCompat.getColor(this, R.color.warn_text))
    }

    private fun showConfirmDialog(info: UserInfo, number: String) {
        val view = layoutInflater.inflate(R.layout.dialog_confirm, null)
        view.findViewById<TextView>(R.id.tvDialogName).text = info.fullName
        view.findViewById<TextView>(R.id.tvDialogRole).text = info.roleToDisplay
        view.findViewById<TextView>(R.id.tvDialogNumber).text = number
        ImageLoader.load(
            info.profileUrl, view.findViewById(R.id.ivDialogProfile), R.drawable.ic_person
        )

        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton(R.string.this_is_me) { d, _ ->
                saveLogin(
                    salepersonId = info.userId,
                    number = number,
                    first = info.firstName,
                    last = info.lastName,
                    username = info.username,
                    profileUrl = info.profileUrl,
                    roleToDisplay = info.roleToDisplay,
                    confirmDate = today(),
                    fetchLiveLocation = info.fetchLiveLocation,
                    // remember WHICH physical SIM slot is the registered one
                    loginSlot = SimManager.effectiveSim(this, selectedSimSubId)?.slotIndex ?: -1
                )
                b.tvHint.text = getString(R.string.monitoring_bg)
                b.tvHint.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
                refreshLoginUi()
                updateToggleUi()   // login done -> the Active switch becomes usable
                if (isActive() && info.fetchLiveLocation) CallMonitorService.pingNow(this)
                d.dismiss()
            }
            .setNegativeButton(R.string.cancel) { d, _ -> d.dismiss() }
            .show()
    }

    // ---- SIM screen -----------------------------------------------------------

    private fun renderSims() {
        val container = b.simContainer
        container.removeAllViews()

        val sims = SimManager.activeSims(this)
        if (sims.isEmpty()) {
            container.addView(hintText("SIM info unavailable. Reopen the app."))
            return
        }

        val selected = SimManager.effectiveSim(this, selectedSimSubId) ?: sims.first()
        selectedSimSubId = selected.subscriptionId

        sims.forEach { sim ->
            container.addView(buildSimCard(sim, sim.subscriptionId == selected.subscriptionId))
        }
        updateToggleUi()   // switch enablement tracks the currently selected SIM
    }

    private fun buildSimCard(sim: SimSlot, selected: Boolean): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(if (selected) R.drawable.bg_card_selected else R.drawable.bg_card)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setOnClickListener {
                if (!selected && !lookupInProgress) {
                    selectedSimSubId = sim.subscriptionId
                    editingSubId = null
                    renderSims()
                    // selecting a SIM is an explicit login attempt for its number
                    val num = SimManager.ownNumber(this@MainActivity, sim.subscriptionId)
                        ?.let { normalizeNumber(it) } ?: ""
                    if (num.length >= 10) { autoAttempted.add(num); startLookup(num) }
                }
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = if (selected) "✓" else "○"
            textSize = 18f
            setTextColor(ContextCompat.getColor(
                this@MainActivity, if (selected) R.color.brand else R.color.text_muted))
            width = dp(26)
        })
        header.addView(TextView(this).apply {
            text = sim.label
            textSize = 15f
            setTextColor(ContextCompat.getColor(
                this@MainActivity, if (selected) R.color.brand else R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        card.addView(header)

        if (selected) {
            val readNum = SimManager.tryReadOwnNumber(this, sim.subscriptionId)
            val savedNum = savedNumberFor(sim.subscriptionId)
            val editing = editingSubId == sim.subscriptionId
            when {
                readNum != null && !editing ->
                    card.addView(numberDisplay(readNum, showEdit = false, sim = sim))
                savedNum.isNotBlank() && !editing ->
                    card.addView(numberDisplay(savedNum, showEdit = true, sim = sim))
                else ->
                    card.addView(numberInput(sim, prefill = savedNum))
            }
        }
        return card
    }

    private fun numberDisplay(number: String, showEdit: Boolean, sim: SimSlot): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(26), dp(8), 0, 0)
            addView(TextView(this@MainActivity).apply {
                text = number
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.brand))
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (showEdit) addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_edit)
                setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                setOnClickListener { editingSubId = sim.subscriptionId; renderSims() }
            })
        }

    private fun numberInput(sim: SimSlot, prefill: String): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(26), dp(10), 0, 0)

            val input = EditText(this@MainActivity).apply {
                hint = getString(R.string.enter_number)
                setText(prefill)
                inputType = android.text.InputType.TYPE_CLASS_PHONE
                textSize = 13f
                setBackgroundResource(R.drawable.bg_input)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            addView(input)

            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.save)
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.white))
                setBackgroundResource(R.drawable.bg_save_button)
                setPadding(dp(16), dp(9), dp(16), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
                setOnClickListener {
                    val v = input.text.toString().trim()
                    if (v.isEmpty()) {
                        input.error = getString(R.string.enter_number)
                        return@setOnClickListener
                    }
                    setSavedNumberFor(sim.subscriptionId, v)
                    editingSubId = null
                    hideKeyboard(input)
                    renderSims()
                    val num = normalizeNumber(v)
                    if (num.length >= 10) { autoAttempted.add(num); startLookup(num) }
                }
            })
        }

    private fun hintText(msg: String) = TextView(this).apply {
        text = msg
        textSize = 13f
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
    }

    private fun hideKeyboard(v: View) {
        getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
