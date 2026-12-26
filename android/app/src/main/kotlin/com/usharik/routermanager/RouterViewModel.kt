package com.usharik.routermanager

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class Phase { STARTING, LOGIN, MAIN }

/** Разделы, которые читаются отдельно от общего снимка, когда пользователь открывает вкладку. */
enum class Section { PARENTAL, ROUTING, LOG }

/** Ключ общего переключателя родительского контроля в [UiState.writingParental]; профили — по своему Index. */
const val PARENTAL_ALL = -1

sealed interface SaveState {
    data object Idle : SaveState
    data object InFlight : SaveState
    data object Done : SaveState
    data class Failed(val message: String) : SaveState
}

/** Опрос домашней сети: [Done.answered] — сколько устройств из списка роутера рассказали о себе. */
sealed interface DiscoveryStatus {
    data object Idle : DiscoveryStatus
    data object Running : DiscoveryStatus
    /** Телефон не в Wi-Fi или Ethernet: спрашивать некого. */
    data object NotOnLan : DiscoveryStatus
    data class Done(val answered: Int) : DiscoveryStatus
}

data class UiState(
    val phase: Phase = Phase.STARTING,
    val address: String = DEFAULT_ADDRESS,
    val username: String = "admin",
    val password: String = "",
    val remember: Boolean = true,
    val routerName: String = "",
    /** Что показала проверка адреса до входа; null — адрес ещё не введён целиком. */
    val check: RouterCheck? = null,
    /** Сертификат роутера по этому адресу уже закреплён; иначе экран входа предупреждает о первом подключении. */
    val knownRouter: Boolean = false,
    val busy: Boolean = false,
    /** Шаг идущего входа: экран показывает, чего ждёт, а не безымянный индикатор. */
    val loginStep: LoginStep? = null,
    val error: String? = null,
    val banner: String? = null,
    val snapshot: RouterSnapshot? = null,
    /** Устройства из снимка плюс запомненные офлайн. */
    val devices: List<RouterDevice> = emptyList(),
    /** Производитель по MAC (из встроенного реестра IEEE); частных адресов здесь нет. */
    val vendors: Map<String, String> = emptyMap(),
    /** Что устройства сообщили о себе в сети, по MAC; помнится между запусками. */
    val identities: Map<String, NetworkIdentity> = emptyMap(),
    val discovery: DiscoveryStatus = DiscoveryStatus.Idle,
    val updatedAt: Long = 0,
    val parental: ParentalControl? = null,
    val routing: Routing? = null,
    val log: List<LogEntry>? = null,
    /** Обрывы связи с провайдером, от новых к старым: из журнала роутера плюс локальная история (журнал короткий). */
    val drops: List<ConnectionDrop> = emptyList(),
    /** Ошибка чтения раздела: экран показывает её с кнопкой «Повторить» вместо бесконечного индикатора. */
    val sectionErrors: Map<Section, String> = emptyMap(),
    /** Разделы, которые сейчас читаются; у каждого своя занятость, чтобы ответ одного не гасил индикатор другого. */
    val sectionsBusy: Set<Section> = emptySet(),
    /** Профили, которые удаляются: их карточки неактивны до ответа роутера. */
    val deletingProfiles: Set<Int> = emptySet(),
    /** Переключатели родительского контроля, запись которых ещё идёт ([PARENTAL_ALL] — общий): рядом с ними индикатор. */
    val writingParental: Set<Int> = emptySet(),
    /** Сколько разделов маршрутов уже прочитано из [ROUTING_PARTS]. */
    val routingProgress: Int = 0,
    /** Устройства (MAC), у которых идёт запись блокировки интернета: их кнопка неактивна до ответа роутера. */
    val blockingDevices: Set<String> = emptySet(),
    /** Сколько устройств осталось в групповой блокировке; 0 — группы нет. */
    val blockingLeft: Int = 0,
    /** Ошибка последней блокировки по MAC: карточка устройства показывает её у кнопки, а не в баннере за собой. */
    val blockErrors: Map<String, String> = emptyMap(),
    val refreshing: Boolean = false,   // обновление по кнопке; фоновый опрос индикатор не показывает
    val saveState: SaveState = SaveState.Idle,
    val rebooting: Boolean = false,
    /** Вход не прошёл из-за сменившегося сертификата: SHA-256 нового, чтобы пользователь мог ему довериться. */
    val certificateFingerprint: String? = null,
    /** Встроенные данные без сети ([DemoRouter]). */
    val demo: Boolean = false,
    /** Подсказка к ошибке «роутер недоступен»: что проверить, или другой адрес роутера, к которому подключён телефон. */
    val hint: UnreachableHint? = null,
    /** До какого момента ([android.os.SystemClock.elapsedRealtime]) вход недоступен после нескольких отказов подряд; 0 — доступен. */
    val loginRetryAt: Long = 0,
    /** Последний вход не прошёл из-за пароля (неверный или роутер заблокировал вход): экран сам показывает, где его искать. */
    val passwordTrouble: Boolean = false,
)

/**
 * Состояние экранов и сессия с роутером. [connect] создаёт клиента по адресу; в тестах — подставной [RouterApi].
 */
private const val REBOOT_WAIT_MS = 180_000L
/** Сколько ждать перед повторной проверкой, что роутер применил принятую настройку. */
private const val APPLY_WAIT_MS = 2_000L
/**
 * Как часто журнал перечитывается в фоне, пока приложение на экране: буфер журнала роутера — несколько часов, и
 * обрыв, не попавший в локальную историю, теряется. Раз в 5 минут — два запроса, на фоне опроса каждые 15 секунд незаметно.
 */
internal const val LOG_POLL_MS = 5 * 60_000L

/** Адрес роутера по умолчанию (VMG8623 и большинство Zyxel). */
internal const val DEFAULT_ADDRESS = "192.168.1.1"

class RouterViewModel(
    app: Application,
    private val discovery: LocalDiscovery = NetworkDiscovery(app),
    /** Сеть телефона: подсказки к ошибке входа, адрес по умолчанию и аналитика. Вызывается не на главном потоке. */
    private val network: () -> NetworkContext = { (app as? ZyxelApp)?.network?.invoke() ?: currentNetwork(app) },
    /** Что за устройство отвечает на адресе роутера, если войти не удалось: уточняет подсказку и аналитику. Не на главном потоке. */
    private val probeRouter: (address: String) -> RouterFingerprint = ::fingerprintRouter,
    private val connect: (address: String, pins: CertificatePins) -> RouterApi,
) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, connect = ::RouterClient)

    private val store = CredentialStore(app)
    val state = MutableStateFlow(UiState(address = store.address, username = store.username))
    private var client: RouterApi? = null
    // Объявлен до session: инициализаторы выполняются по порядку, и область сессии создаётся уже с ним.
    /** Неожиданное исключение в запросе (незнакомая прошивка сломала разбор) не роняет приложение, а видно в баннере. */
    private val unexpected = CoroutineExceptionHandler { _, e ->
        Telemetry.error("session", e)
        // Сбрасываем всё, что могло остаться «в работе»: иначе раздел, кнопка «Сохранить» или переключатели зависнут до
        // нового входа. Обработчик вызывается на главном потоке (область сессии — viewModelScope).
        parentalWrites = 0
        writing.clear()
        // Блокировки не трогаем: исключение в другой корутине их запись не прерывает, а свою уборку она делает в finally.
        state.update {
            it.copy(
                banner = text(RouterException.BadResponse), sectionsBusy = emptySet(), refreshing = false, deletingProfiles = emptySet(),
                writingParental = emptySet(), saveState = if (it.saveState == SaveState.InFlight) SaveState.Failed(text(RouterException.BadResponse)) else it.saveState,
                discovery = if (it.discovery == DiscoveryStatus.Running) DiscoveryStatus.Idle else it.discovery,
            )
        }
        restartPolling()   // опрос мог упасть вместе с этим исключением
    }

    /** Все запросы текущего входа: выход и потеря сессии отменяют их, и поздний ответ не попадёт на экран входа. */
    private var session: CoroutineScope = newSessionScope()
    private var pollJob: Job? = null
    private var foreground = false
    private var rebootNoticeUntil = 0L
    private var parentalWrites = 0   // только с главного потока
    /** Растёт при каждой записи родительского контроля: чтение, во время которого началась запись, устарело. Только с главного потока. */
    private var parentalWriteSeq = 0
    /** Сколько записей ждёт каждый переключатель: две подряд не должны погасить индикатор после первой. Главный поток. */
    private val writing = mutableMapOf<Int, Int>()
    /** Номер попытки входа: отменённая попытка, вернувшись, не трогает экран. Главный поток. */
    private var loginAttempt = 0
    /** Клиент идущего входа — чтобы «Отмена» могла его закрыть. */
    private var pendingLogin: RouterApi? = null
    /** Отказов роутера во входе подряд (см. [countsTowardsCooldown]): от них зависит пауза перед следующим входом. Главный поток. */
    private var refusedLogins = 0
    /** Неудачных входов подряд любого рода — для аналитики. Главный поток. */
    private var failedLogins = 0
    /** Последний неудачный вход, о котором пользователь может попросить «поддержите мой роутер»: что известно об устройстве. */
    private var lastTrouble: Map<String, Any> = emptyMap()
    /** Адреса, по которым уже отправлен [RouterFingerprint] в этом процессе: одно событие на устройство, а не на каждую попытку. */
    private val fingerprinted = mutableSetOf<String>()
    /** Разделы, о результате чтения которых уже сообщено в этой сессии (раздел и исход). */
    private val reportedSections = mutableSetOf<String>()
    /**
     * Записи родительского контроля идут по одной: профили адресуются по Index, и запись, вклинившаяся между
     * удалением и перечитыванием списка, могла бы попасть в другой профиль.
     */
    private val parentalQueue = Mutex()
    /** Пользователь остановил групповую блокировку. Главный поток. */
    private var stopBlocking = false
    /**
     * Блокировки интернета, ещё не подтверждённые роутером: MAC → новое значение. Фоновый опрос, снятый до записи,
     * иначе вернул бы старый флаг, и отметка «заблок.» мигнула бы. Только с главного потока.
     */
    private val pendingBlocks = mutableMapOf<String, Boolean>()
    /** Растёт при записи блокировки: снимок опроса, начатый до неё, мог застать старый флаг и не применяется. Главный поток. */
    private var blockSeq = 0
    private var writeError: String? = null   // текст ошибки записи; держится, пока запись не пройдёт или баннер не закроют

    private val breaks = MutableSharedFlow<AdBreakEvent>(extraBufferCapacity = 4)
    /** Паузы, когда пользователь закончил дело; интерфейс решает, показать ли рекламу. */
    val adBreaks: SharedFlow<AdBreakEvent> = breaks.asSharedFlow()

    private fun actionStarted() = android.os.SystemClock.elapsedRealtime()

    private fun newSessionScope() = viewModelScope + SupervisorJob(viewModelScope.coroutineContext[Job]) + unexpected

    private fun endSession() {
        pollJob?.cancel()
        session.cancel()
        session = newSessionScope()
        // Запросы, ещё ждущие очереди к роутеру, после этого не войдут заново с паролем из замыкания.
        client?.close()
        client = null
        parentalWrites = 0
        writing.clear()
        pendingBlocks.clear()
        rebootNoticeUntil = 0
        writeError = null
        lastSavedHistory = null
    }

    /** Запрос с восстановлением сессии: при устаревшем токене входит заново один раз. */
    private suspend fun <T> recovering(c: RouterApi, retry: Boolean = true, block: () -> T): T {
        val s = state.value
        return withContext(Dispatchers.IO) {
            val generation = c.sessionGeneration
            withSessionRecovery(retry, {
                if (s.password.isEmpty() && !s.demo) throw RouterException.SessionExpired
                c.reloginIfUnchanged(generation, s.username, s.password)
            }, block)
        }
    }

    /** Отказ в повторном входе нельзя глушить баннером: дальнейшие попытки могут заблокировать вход на роутере. */
    private fun sessionLost(e: RouterException): Boolean {
        if (!isLoginFailure(e)) return false
        loginFailed(e)
        return true
    }

    // Background refreshes must not wipe the reboot notice while the router is going down.
    private fun bannerAfterRefresh(text: String?, current: String?) = bannerAfterPoll(text, current, System.currentTimeMillis() < rebootNoticeUntil, writeError)

    // Локальная история устройств: роутер забывает отключившиеся устройства, а мы их помним. В демо-режиме не ведётся.
    private val devPrefs = app.getSharedPreferences("devices", android.content.Context.MODE_PRIVATE)
    private var history: DeviceHistory? = null
    private var historyKey = ""

    private fun historyFor(address: String): DeviceHistory {
        val key = "known:" + address.trim()
        if (history == null || historyKey != key) {
            history = DeviceHistory(devPrefs.getString(key, null))
            historyKey = key
        }
        return history!!
    }

    private var lastSavedHistory: String? = null

    // Локальная история обрывов связи (см. ConnectionDrops.kt). В демо-режиме живёт только в памяти.
    private var dropLog = DropLog()
    private var dropKey = ""
    private var lastLogRead = 0L

    private fun dropsKey(address: String) = "drops:" + address.trim()

    /** Журнал и состояние линии одним заходом; линию отдают не все роутеры, её отсутствие — не ошибка. */
    private fun readLog(c: RouterApi): Pair<List<LogEntry>, LineStats?> {
        val log = c.systemLog()
        val line = try { c.lineStats() } catch (e: RouterException.SessionExpired) { throw e } catch (_: RouterException) { null }
        return log to line
    }

    /** Новое чтение журнала: обрывы из него сливаются с историей, история сохраняется, если изменилась. */
    private fun applyLog(log: List<LogEntry>, line: LineStats?) {
        val s = state.value
        val now = System.currentTimeMillis() / 1000
        // Снимок мог быть снят до 15 секунд назад: времена работы приводятся к текущему моменту.
        val age = (now - s.updatedAt / 1000).coerceAtLeast(0)
        val link = s.snapshot?.let { LinkStatus(it.uptime + age, it.internetUp, if (it.internetUp) it.internetUptime + age else 0, it.encapsulation.startsWith("PPP"), line) }
        val before = dropLog
        dropLog = before.record(log, link, now)
        if (!s.demo && dropLog != before) {
            val key = dropKey
            val json = dropLog.toJson()
            viewModelScope.launch(Dispatchers.IO) { devPrefs.edit().putString(key, json).apply() }
            val added = dropLog.drops.size - before.drops.size
            // Только число: времени, адресов и строк журнала в событии нет.
            if (added > 0) Telemetry.event("connection_drops_found", mapOf("new" to added, "stored" to dropLog.drops.size))
        }
        state.update { it.copy(log = log, drops = dropLog.drops.asReversed()) }
    }

    /** Фоновое чтение журнала. Ошибки не показываются и вход не повторяется: сессией занимается опрос снимка. */
    private suspend fun pollLog() {
        val c = client ?: return
        lastLogRead = System.currentTimeMillis()
        try {
            val (log, line) = withContext(Dispatchers.IO) { readLog(c) }
            if (client === c) applyLog(log, line)
        } catch (_: RouterException) {
        }
    }

    /** Пишет историю на диск в фоне и только если она изменилась: опрос идёт каждые 15 секунд. */
    private fun persistHistory(json: String?) {
        if (json == null || json == lastSavedHistory) return
        lastSavedHistory = json
        val key = historyKey
        viewModelScope.launch(Dispatchers.IO) { devPrefs.edit().putString(key, json).apply() }
    }

    /** Новый снимок: устройства — вместе с историей. */
    private fun applySnapshot(snapshot: RouterSnapshot) {
        val s = state.value
        val merged = if (s.demo) snapshot.devices else historyFor(s.address).let { h ->
            persistHistory(h.record(snapshot.devices, System.currentTimeMillis() / 1000))
            h.merge(snapshot.devices)
        }
        val devices = withPendingBlocks(merged)
        state.update { it.copy(snapshot = snapshot, devices = devices, updatedAt = System.currentTimeMillis(), banner = bannerAfterRefresh(null, it.banner)) }
        updateVendors()
    }

    private fun withPendingBlocks(devices: List<RouterDevice>): List<RouterDevice> =
        if (pendingBlocks.isEmpty()) devices else devices.map { d -> pendingBlocks[d.mac]?.let { d.copy(blocked = it) } ?: d }

    fun setInternetBlocked(mac: String, blocked: Boolean) = setInternetBlocked(listOf(mac), blocked)

    /**
     * Блокирует или разрешает устройствам интернет флагом роутера, по одному. Отметки в списке меняются сразу; при отказе
     * роутера возвращается значение из последнего снимка. Запись и перечитывание разделены: сбой чтения после принятой
     * записи — не отказ, и запись из-за него не повторяется. Перечитывание одно на всю группу.
     */
    fun setInternetBlocked(macs: List<String>, blocked: Boolean) {
        val c = client ?: return
        val group = macs.distinct().filter { it.isNotEmpty() && it !in state.value.blockingDevices && it !in pendingBlocks }
        if (group.isEmpty()) return
        val batch = group.size > 1
        if (batch && state.value.blockingLeft > 0) return
        if (batch) stopBlocking = false
        group.forEach { pendingBlocks[it] = blocked }
        blockSeq++
        state.update { it.copy(blockingDevices = it.blockingDevices + group, blockingLeft = if (batch) group.size else it.blockingLeft, blockErrors = it.blockErrors - group.toSet(), devices = withPendingBlocks(it.devices)) }
        session.launch {
            val accepted = mutableListOf<String>()
            try {
                for ((i, mac) in group.withIndex()) {
                    if (batch && stopBlocking) { group.drop(i).forEach { rollbackBlock(it, blocked) }; break }
                    try {
                        // Флаг ставится, а не переключается, поэтому запись можно повторить после нового входа.
                        recovering(c) { c.setInternetBlocked(mac, blocked) }
                        // Вышли из сессии, пока шла запись: ни баннер, ни отметки, ни вход новой сессии не трогаем.
                        if (client !== c) return@launch
                        accepted += mac
                    } catch (e: RouterException) {
                        if (client !== c) return@launch
                        if (sessionLost(e)) return@launch
                        // Роутер пропал — остальные устройства ждали бы тайм-аута каждое.
                        val failed = if (e is RouterException.Unreachable || e is RouterException.SessionExpired) group.drop(i) else listOf(mac)
                        failed.forEach { rollbackBlock(it, blocked, e) }
                        if (failed.size > 1) break
                    }
                    if (batch) state.update { it.copy(blockingLeft = group.size - i - 1) }
                }
                if (accepted.isEmpty()) return@launch
                writeError = null
                Telemetry.event("internet_blocking_set", mapOf("blocked" to blocked, "devices" to accepted.size))
                val seq = ++blockSeq   // опрос, начатый во время записи, тоже мог застать старый флаг
                fun ignored(s: RouterSnapshot) = accepted.filter { mac -> s.devices.any { it.mac == mac && it.blocked != blocked } }
                var snapshot = readSnapshot(c)
                // Роутер ответил «успех», а флаг прежний: даём ему время и проверяем ещё раз, прежде чем говорить об этом.
                if (snapshot != null && ignored(snapshot).isNotEmpty()) { delay(APPLY_WAIT_MS); snapshot = readSnapshot(c) ?: snapshot }
                if (client !== c) return@launch
                pendingBlocks.keys.removeAll(group.toSet())
                // Не прочиталось — отметка остаётся принятым значением до следующего опроса. Если за это время
                // началась запись для другого устройства, наш снимок для него устарел: её собственный снимок новее.
                if (snapshot != null && blockSeq == seq) {
                    applySnapshot(snapshot)
                    val lost = ignored(snapshot)
                    if (lost.isNotEmpty()) {
                        Telemetry.event("write_ignored", mapOf("operation" to "internet_blocking", "model" to snapshot.model.ifEmpty { "unknown" }))
                        val message = text(RouterException.NotApplied)
                        state.update { st -> st.copy(banner = message, blockErrors = st.blockErrors + lost.associateWith { message }) }
                    }
                }
            } finally {
                // Карта и набор после конца сессии уже очищены; в новой сессии те же MAC — чужие записи.
                if (client === c) {
                    pendingBlocks.keys.removeAll(group.toSet())
                    state.update { it.copy(blockingDevices = it.blockingDevices - group.toSet(), blockingLeft = if (batch) 0 else it.blockingLeft) }
                }
            }
        }
    }

    /** Прекращает групповую блокировку после текущего устройства; уже изменённые остаются изменёнными. */
    fun stopBlocking() { stopBlocking = true }

    private suspend fun readSnapshot(c: RouterApi): RouterSnapshot? =
        try { withContext(Dispatchers.IO) { c.snapshot() } } catch (_: RouterException) { null }

    /** Устройство не изменилось: отметка снова как в последнем снимке; [e] — отказ, который надо показать. */
    private fun rollbackBlock(mac: String, blocked: Boolean, e: RouterException? = null) {
        pendingBlocks.remove(mac)
        val known = state.value.snapshot?.devices?.firstOrNull { it.mac == mac }?.blocked ?: !blocked
        state.update { st ->
            st.copy(
                banner = e?.let(::text) ?: st.banner, blockErrors = if (e != null) st.blockErrors + (mac to text(e)) else st.blockErrors,
                blockingDevices = st.blockingDevices - mac, devices = st.devices.map { if (it.mac == mac) it.copy(blocked = known) else it },
            )
        }
    }

    fun forgetDevice(mac: String) {
        val s = state.value
        if (s.demo) return
        val h = historyFor(s.address)
        persistHistory(h.forget(mac))
        state.update { it.copy(devices = withPendingBlocks(h.merge(it.snapshot?.devices.orEmpty())), identities = it.identities - mac) }
        saveIdentities()
    }

    private val oui = OuiDatabase.fromAssets(app)

    /** Производители для новых MAC; справочник читается один раз в фоне. */
    private fun updateVendors() {
        val missing = state.value.devices.map { it.mac }.filter { it.isNotEmpty() && it !in state.value.vendors }
        if (missing.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            if (!oui.load()) return@launch
            val found = missing.mapNotNull { mac -> oui.vendor(mac)?.let { mac to it } }.toMap()
            if (found.isNotEmpty()) state.update { it.copy(vendors = it.vendors + found) }
        }
    }

    private fun identitiesKey(address: String) = "identities:" + address.trim()

    private fun saveIdentities() {
        val s = state.value
        if (s.demo) return
        val key = identitiesKey(s.address)
        val json = identitiesToJson(s.identities)
        viewModelScope.launch(Dispatchers.IO) { devPrefs.edit().putString(key, json).apply() }
    }

    private var discoveredThisSession = false
    private var discoveryJob: Job? = null

    /**
     * Спрашивает устройства в сети о них самих. [auto] — при первом открытии списка устройств: один раз за вход,
     * а повтор — только по кнопке. Ответы сопоставляются с устройствами роутера по IP.
     */
    fun discoverDevices(auto: Boolean = false) {
        val s = state.value
        if (s.discovery == DiscoveryStatus.Running || client == null || (auto && discoveredThisSession)) return
        discoveredThisSession = true
        val byIp = s.snapshot?.devices.orEmpty().filter { it.online && it.ip.isNotEmpty() && it.mac.isNotEmpty() }.associate { it.ip to it.mac }
        val source = if (s.demo) DemoDiscovery() else discovery
        state.update { it.copy(discovery = DiscoveryStatus.Running) }
        val c = client
        discoveryJob = session.launch {
            val result = try {
                source.discover(byIp.keys.toList())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e   // выход или конец сессии: результат никому не нужен
            } catch (e: Exception) {
                Telemetry.error("discovery", e)
                DiscoveryResult(emptyMap())
            }
            if (client !== c) return@launch
            val found = result.identities.mapNotNull { (ip, id) -> byIp[ip]?.let { it to id } }.toMap()
            state.update {
                it.copy(
                    identities = it.identities + found.mapValues { (mac, id) -> id + (it.identities[mac] ?: NetworkIdentity()) },
                    discovery = if (result.onLan) DiscoveryStatus.Done(found.size) else DiscoveryStatus.NotOnLan,
                )
            }
            if (found.isNotEmpty()) saveIdentities()
            Telemetry.event("devices_discovered", mapOf("answered" to found.size, "on_lan" to if (result.onLan) "yes" else "no"))
        }
    }

    // Объявлены до init: проверка роутера стартует прямо из него и может обратиться к ним ещё в конструкторе.
    private var probeJob: Job? = null
    /** Проверки, о которых уже сообщено в этом процессе (адрес и итог): одно событие, а не на каждое открытие экрана. */
    private val reportedChecks = mutableSetOf<String>()

    /** Блокировка входа роутером: адрес и до какого момента (elapsedRealtime). Только для него кнопка «Войти» ждёт. */
    private var lock: Pair<String, Long>? = null

    init {
        viewModelScope.launch {
            // Первый запуск: роутер, к которому подключён телефон, вероятнее адреса по умолчанию (у многих 192.168.0.1 или 10.0.0.1).
            if (!store.hasAddress) {
                val gateway = withContext(Dispatchers.IO) { network().gateway }
                if (gateway != null && gateway != state.value.address && state.value.phase == Phase.STARTING) {
                    state.update { it.copy(address = gateway) }
                    Telemetry.event("address_from_gateway")
                }
            }
            probe()
            val saved = withContext(Dispatchers.IO) { store.readPassword() }
            val known = store.pins.get(RouterClient.hostOf(state.value.address)) != null
            if (saved != null) state.update { it.copy(password = saved) }
            // Без закреплённого сертификата пароль автоматически не отправляется: в чужой сети по тому же адресу
            // может ответить чужое устройство. Пользователь сам нажмёт «Войти» после предупреждения.
            // Пока читался пароль, пользователь мог уже открыть демо-режим: тогда экран не трогаем.
            if (state.value.phase != Phase.STARTING) return@launch
            val locked = System.currentTimeMillis() < store.lockedUntil
            if (saved != null && known && !locked) login() else state.update { it.copy(phase = Phase.LOGIN) }
            val left = ((store.lockedUntil - System.currentTimeMillis() + 999) / 1000).toInt()
            val host = RouterClient.hostOf(state.value.address)
            if (locked && left > 0 && store.lockedHost.let { it.isEmpty() || it == host }) showLock(host, left)
        }
    }

    /** Приложение открыли, пока роутер ещё не принимает вход: говорим, сколько ждать, а не даём продлить блокировку. */
    private fun showLock(host: String, seconds: Int) {
        val until = android.os.SystemClock.elapsedRealtime() + seconds * 1000L
        lock = host to until
        state.update { it.copy(error = text(RouterException.Locked(seconds)), loginRetryAt = until, passwordTrouble = true) }
    }

    /** Текст ошибки на языке пользователя. */
    private fun text(e: Throwable): String = routerErrorText(getApplication<Application>().resources, e)

    fun edit(transform: (UiState) -> UiState) = state.update(transform)

    fun setAddress(value: String) {
        if (state.value.busy) return   // адрес входа, который уже идёт, менять нельзя: история и сведения легли бы не туда
        state.update {
            if (it.address == value) return@update it
            // Подсказка «телефон подключён к другому адресу» живёт, пока введён не он; остальные относятся к прежнему
            // адресу и пропадают вместе с текстом ошибки — иначе красная ошибка висела бы без объяснения.
            val hint = (it.hint as? UnreachableHint.OtherAddress)?.takeIf { h -> h.gateway != value.trim() }
            // Блокировка относится к тому роутеру, который её поставил: к другому адресу входить можно сразу.
            val retryAt = lock?.let { (host, until) -> if (host == RouterClient.hostOf(value)) until else 0L } ?: it.loginRetryAt
            it.copy(address = value, certificateFingerprint = null, hint = hint, error = if (hint != null) it.error else null, loginRetryAt = retryAt, passwordTrouble = false)
        }
        probe(debounceMs = 700)
    }

    /** Кнопка в подсказке: подставить адрес роутера, к которому подключён телефон. */
    fun useGatewayAddress() {
        val s = state.value
        val gateway = ((s.hint ?: s.check?.hint) as? UnreachableHint.OtherAddress)?.gateway ?: return
        Telemetry.event("gateway_address_used")
        setAddress(gateway)
        state.update { it.copy(hint = null, error = null) }
    }

    /**
     * Узнаёт роутер по адресу до входа и без пароля: модель и подходит ли он приложению (см. [RouterCheck]). Отпечаток
     * при этом не закрепляется (см. [SessionPins]). Входу проверка не мешает: кнопка доступна при любом итоге.
     * При вводе адреса — с паузой и отменой прошлой проверки: иначе каждая цифра запускала бы запрос к роутеру.
     */
    fun probe(debounceMs: Long = 0) {
        val address = state.value.address
        val known = runCatching { store.pins.get(RouterClient.hostOf(address)) != null }.getOrDefault(false)
        val complete = RouterClient.parseAddress(address)?.let { RouterClient.isPrivateIPv4(it.first) } == true
        state.update { it.copy(knownRouter = known, routerName = "", check = if (complete) RouterCheck.Checking else null) }
        probeJob?.cancel()
        probeJob = if (!complete) null else viewModelScope.launch {
            delay(debounceMs)
            val check = checkRouter(address)
            if (state.value.address == address) state.update { it.copy(routerName = (check as? RouterCheck.Supported)?.name.orEmpty(), check = check) }
        }
    }

    /** Возврат на экран входа (из настроек Wi-Fi, из браузера): роутер, который не удалось определить, проверяется заново. */
    fun recheckRouter() {
        val s = state.value
        if (s.phase == Phase.LOGIN && !s.busy && s.check is RouterCheck.Unknown) probe()
    }

    private suspend fun checkRouter(address: String): RouterCheck {
        val net = phoneNetwork()
        var client: RouterApi? = null
        var identity: RouterIdentity? = null
        var failure: Throwable? = null
        val noWifi = needsWifiBeforeLogin(address, net)
        if (!noWifi) withContext(Dispatchers.IO) {
            runCatching { connect(address, store.pins).also { client = it }.identify() }.onSuccess { identity = it }.onFailure { failure = it }
        }
        val basic = identity?.basic
        var fingerprint: RouterFingerprint? = null
        var cause: UnreachableCause? = null
        val check = when {
            noWifi -> RouterCheck.Unknown(UnreachableHint.NoWifi).also { cause = UnreachableCause.NO_WIFI }
            identity?.support == RouterSupport.YES -> RouterCheck.Supported(listOf(basic!!.model, basic.firmware).filter { it.isNotEmpty() }.joinToString(" · "))
            identity?.support == RouterSupport.NO -> {
                fingerprint = fingerprintOf(address)
                RouterCheck.Unsupported(unsupportedHint(basic!!.model, fingerprint))
            }
            failure is RouterException.Unreachable -> {
                val trouble = unreachableTrouble(address, net, client?.lastRequest?.ioError.orEmpty())
                fingerprint = trouble.fingerprint
                cause = trouble.cause
                checkOfUnreachable(trouble.hint)
            }
            // Сменился сертификат или ответ не разобрать: что с этим делать, скажет сам вход.
            else -> RouterCheck.Unknown(null)
        }
        if (reportedChecks.add("${RouterClient.hostOf(address)}:${check.code()}:${cause?.code}")) {
            Telemetry.event("router_checked", buildMap {
                put("result", check.code())
                put("model", basic?.model.orEmpty().ifEmpty { "unknown" })
                put("net", net.link.code())
                put("gateway", gatewayMatch(address, net))
                put("default_address", if (RouterClient.hostOf(address) == DEFAULT_ADDRESS) "yes" else "no")
                cause?.let { put("cause", it.code) }
                check.hint?.let { put("hint", it.code()) }
                (failure as? RouterException)?.let { put("reason", loginFailureReason(it)) }
                fingerprint?.let { putAll(it.params()) }
            })
        }
        // «Попросить поддержать» можно и до входа: просьба должна назвать это устройство.
        if (check.hint != null) lastTrouble = buildMap {
            put("reason", "precheck")
            put("model", basic?.model.orEmpty().ifEmpty { "unknown" })
            check.hint?.let { put("hint", it.code()) }
            fingerprint?.let { putAll(it.params()) }
        }
        return check
    }

    private suspend fun phoneNetwork(): NetworkContext = withContext(Dispatchers.IO) { runCatching { network() }.getOrDefault(NetworkContext.UNKNOWN) }

    private suspend fun fingerprintOf(address: String): RouterFingerprint =
        withContext(Dispatchers.IO) { runCatching { probeRouter(address) }.getOrDefault(RouterFingerprint.NONE) }

    private class UnreachableTrouble(val hint: UnreachableHint, val cause: UnreachableCause, val fingerprint: RouterFingerprint?)

    /** Почему роутер не ответил: по сети телефона, а если она в порядке — по тому, что отвечает на его адресе. */
    private suspend fun unreachableTrouble(address: String, net: NetworkContext, io: String): UnreachableTrouble {
        val base = unreachableHint(address, net)
        val fingerprint = if (base == UnreachableHint.NotResponding || base == UnreachableHint.Generic) fingerprintOf(address) else null
        val cause = unreachableCause(base, io, fingerprint)
        return UnreachableTrouble(if (fingerprint != null) refineHint(base, fingerprint.vendor, cause) else base, cause, fingerprint)
    }

    suspend fun login() {
        val s = state.value
        val attempt = ++loginAttempt
        val startedAt = android.os.SystemClock.elapsedRealtime()
        state.update { it.copy(busy = true, error = null, hint = null, certificateFingerprint = null, passwordTrouble = false, loginStep = LoginStep.CONNECTING) }
        var c: RouterApi? = null
        // Отменённый вход доходит до конца в фоне (блокирующий запрос не прервать) — его результат не нужен,
        // а сессию, если роутер успел её открыть, закрываем, чтобы не занимать место для следующего входа.
        fun abandoned(): Boolean {
            if (attempt == loginAttempt) return false
            c?.let { viewModelScope.launch(Dispatchers.IO) { runCatching { it.logout() } } }
            return true
        }
        val step = { next: LoginStep -> state.update { if (attempt == loginAttempt && it.busy) it.copy(loginStep = next) else it } }
        // Телефон не в Wi-Fi, а адрес локальный: сразу просим подключиться, не дожидаясь таймаута соединения.
        val net = phoneNetwork()
        if (attempt != loginAttempt) return
        if (needsWifiBeforeLogin(s.address, net)) {
            loginFailed(RouterException.Unreachable, null, precheck = true)
            return
        }
        try {
            val trusted = trustOnce?.takeIf { it.first == RouterClient.hostOf(s.address) }
            trustOnce = null
            val client = connect(s.address, trusted?.let { (host, fp) -> TrustedPins(store.pins, host, fp) } ?: store.pins)
            c = client
            pendingLogin = client
            val snapshot = withContext(Dispatchers.IO) {
                client.login(s.username, s.password, step)
                step(LoginStep.LOADING)
                client.snapshot()
            }
            if (abandoned()) return
            pendingLogin = null
            // Сохраняем только вход, от которого пользователь не отказался: отменённый не должен ни запомнить роутер
            // для автовхода, ни стереть пароль, сохранённый более новой попыткой.
            withContext(Dispatchers.IO) {
                store.address = s.address
                store.username = s.username
                // Сбой Keystore не должен срывать удачный вход; пароль просто не запомнится.
                if (s.remember) runCatching { store.savePassword(s.password) } else store.clearPassword()
            }
            if (attempt != loginAttempt) return abandonedAfterSave(client)
            startSession(client, snapshot, demo = false)
            Telemetry.router(snapshot.model, snapshot.firmware, routerDetails(snapshot))
            Telemetry.event("login_succeeded", mapOf(
                "devices" to snapshot.devices.count { it.online }, "remembered" to if (s.remember) "yes" else "no", "after_failures" to failedLogins,
                "login_ms" to android.os.SystemClock.elapsedRealtime() - startedAt,
            ))
            refusedLogins = 0
            failedLogins = 0
            state.update { it.copy(loginRetryAt = 0) }
        } catch (e: RouterException) {
            if (abandoned()) return
            pendingLogin = null
            // Истёкшая сессия посреди входа — это отказ в данных сразу после принятого пароля (HTTP 401/403/504):
            // новый вход его не исправит. Открытую сессию закрываем, чтобы она не заняла место на роутере.
            val failure = if (e is RouterException.SessionExpired) RouterException.DataRefused(c?.lastRequest?.status ?: 0) else e
            if (failure is RouterException.DataRefused) c?.let { opened -> viewModelScope.launch(Dispatchers.IO) { runCatching { opened.logout() } } }
            loginFailed(failure, c)
        } catch (e: Exception) {
            if (abandoned()) return
            pendingLogin = null
            // Keystore или разбор RSA-ключа могут бросить не-RouterException — не роняем приложение.
            Telemetry.error("login", e)
            loginFailed(RouterException.BadLoginData, c)
        }
    }

    /** Отмену нажали, пока сохранялись данные входа: сессию на роутере закрываем, экран не трогаем. */
    private fun abandonedAfterSave(c: RouterApi) {
        viewModelScope.launch(Dispatchers.IO) { runCatching { c.logout() } }
    }

    /** «Отмена» долгого входа: клиент закрывается, экран сразу возвращается к форме входа. */
    fun cancelLogin() {
        if (!state.value.busy) return
        loginAttempt++
        pendingLogin?.close()
        pendingLogin = null
        Telemetry.event("login_cancelled", mapOf("step" to (state.value.loginStep?.name?.lowercase() ?: "none")))
        state.update { it.copy(phase = Phase.LOGIN, busy = false, loginStep = null) }
    }

    private fun startSession(c: RouterApi, snapshot: RouterSnapshot, demo: Boolean) {
        endSession()
        client = c
        discoveredThisSession = false
        reportedSections.clear()
        val identities = if (demo) emptyMap() else identitiesFromJson(devPrefs.getString(identitiesKey(state.value.address), null))
        dropKey = dropsKey(state.value.address)
        dropLog = if (demo) DropLog() else DropLog.fromJson(devPrefs.getString(dropKey, null))
        lastLogRead = 0
        state.update {
            it.copy(
                phase = Phase.MAIN, demo = demo, busy = false, loginStep = null, banner = null, identities = identities, discovery = DiscoveryStatus.Idle, knownRouter = !demo || it.knownRouter,
                parental = null, routing = null, log = null, drops = dropLog.drops.asReversed(), sectionErrors = emptyMap(), saveState = SaveState.Idle, rebooting = false,
                sectionsBusy = emptySet(), deletingProfiles = emptySet(), writingParental = emptySet(), blockingDevices = emptySet(), blockingLeft = 0, blockErrors = emptyMap(), refreshing = false,
            )
        }
        applySnapshot(snapshot)
        restartPolling()
    }

    fun submitLogin() {
        val s = state.value
        if (s.busy || android.os.SystemClock.elapsedRealtime() < s.loginRetryAt) return
        viewModelScope.launch { login() }
    }

    /**
     * «Попросите поддержать мой роутер» под подсказкой о неподдерживаемом устройстве: событие с тем, что о нём известно
     * (коды и обозначение модели, без адресов). По числу таких просьб видно, какие модели добавлять первыми.
     */
    fun requestSupport() {
        Telemetry.event("support_requested", lastTrouble.ifEmpty { mapOf("reason" to "unknown") })
    }

    /** Демо-режим: те же экраны на встроенных данных, без сети и без сохранённого пароля. */
    fun startDemo() {
        if (state.value.busy) return
        val demo = DemoRouter()
        startSession(demo, demo.snapshot(), demo = true)
        Telemetry.event("demo_started")
    }

    /**
     * Пользователь решил, что сертификат сменился законно (сброс, прошивка): закрепляем именно тот отпечаток, который
     * он видел на экране, и входим. Другой подменённый сертификат при этом всё равно не пройдёт.
     */
    fun trustNewCertificate() {
        val fingerprint = state.value.certificateFingerprint ?: return
        trustOnce = RouterClient.hostOf(state.value.address) to fingerprint
        Telemetry.event("certificate_retrusted")
        submitLogin()
    }

    /** Отпечаток, которому пользователь решил доверять; сохраняется только если вход с ним удастся. */
    private var trustOnce: Pair<String, String>? = null

    // Saved credentials are dropped after a rejected login, so the app can never cause a router lockout by retrying.
    /** [attempt] — клиент неудачного входа, если это вход с экрана; иначе — клиент текущей сессии (повторный вход). */
    private fun loginFailed(e: RouterException, attempt: RouterApi? = null, precheck: Boolean = false) {
        val s = state.value
        val failedClient = attempt ?: client
        failedLogins++
        if (countsTowardsCooldown(e)) refusedLogins++
        val locked = (e as? RouterException.Locked)?.let { lockSeconds(it.seconds) }
        val pause = maxOf(loginCooldownMs(refusedLogins), (locked ?: 0) * 1000L)
        val address = s.address
        val phase = s.phase.name.lowercase()
        val step = s.loginStep?.name?.lowercase() ?: "none"
        val trace = failedClient?.lastRequest
        val model = failedClient?.routerModel.orEmpty()
        val attempts = failedLogins
        // Сеть телефона читается в фоне (обращение к системной службе); событие уходит следом, экран ждать не должен.
        val basic = failedClient?.basicTrace
        viewModelScope.launch {
            val net = phoneNetwork()
            val unsupported = e is RouterException.UnsupportedRouter
            // Роутер не ответил по HTTPS, а телефон в его сети, или ответил, но не как Zyxel: смотрим, что это за устройство.
            val trouble = if (e is RouterException.Unreachable) unreachableTrouble(address, net, trace?.ioError.orEmpty()) else null
            val fingerprint = if (unsupported) fingerprintOf(address) else trouble?.fingerprint
            val vendor = fingerprint?.vendor
            val hint = if (unsupported) unsupportedHint(model, fingerprint) else trouble?.hint
            val reason = loginFailureReason(e)
            if (fingerprint != null && fingerprinted.add(RouterClient.hostOf(address))) {
                fingerprint.vendor.code.let { Telemetry.userProperty("router_vendor", it) }
                Telemetry.event("router_fingerprint", fingerprint.params() + buildMap {
                    put("reason", reason)
                    put("model", model.ifEmpty { "unknown" })
                    put("gateway", gatewayMatch(address, net))
                    put("default_address", if (RouterClient.hostOf(address) == DEFAULT_ADDRESS) "yes" else "no")
                    basic?.let { putAll(basicParams(it)) }
                    trace?.let { put("endpoint", it.endpoint); put("http", it.status) }
                })
            }
            lastTrouble = buildMap {
                put("reason", reason)
                put("model", model.ifEmpty { "unknown" })
                hint?.let { put("hint", it.code()) }
                fingerprint?.let { putAll(it.params()) }
                basic?.let { putAll(basicParams(it)) }
            }
            Telemetry.event(
                "login_failed",
                buildMap {
                    put("reason", reason)
                    put("phase", phase)
                    put("step", step)
                    put("attempt", attempts)
                    put("net", net.link.code())
                    put("gateway", gatewayMatch(address, net))
                    put("model", model.ifEmpty { "unknown" })
                    put("default_address", if (RouterClient.hostOf(address) == DEFAULT_ADDRESS) "yes" else "no")
                    trace?.let {
                        put("endpoint", it.endpoint)
                        put("http", it.status)
                        if (it.ioError.isNotEmpty()) put("io", it.ioError)
                    }
                    if (e is RouterException.LoginRejected) put("detail", e.detail.take(40))
                    if (pause > 0) put("cooldown_s", pause / 1000)
                    hint?.let { put("hint", it.code()) }
                    trouble?.let { put("cause", it.cause.code) }
                    vendor?.let { put("vendor", it.code) }
                    if (precheck) put("precheck", "no_wifi")
                    // Ответил как Zyxel, но модель не назвал: какие поля пришли — чтобы понять, что это за прошивка.
                    if (model.isEmpty()) basic?.let { putAll(basicParams(it)) }
                },
            )
            // Подсказка — только если на экране всё ещё эта ошибка: новых входов не было и адрес не меняли.
            if (hint != null && failedLogins == attempts) {
                state.update { if (it.phase == Phase.LOGIN && !it.busy && it.address == address && it.error != null) it.copy(hint = hint) else it }
            }
        }
        val retryAt = if (pause > 0) android.os.SystemClock.elapsedRealtime() + pause else 0
        lock = if (locked == null) null else {
            store.lockedUntil = System.currentTimeMillis() + locked * 1000L
            store.lockedHost = RouterClient.hostOf(address)
            RouterClient.hostOf(address) to retryAt
        }
        if (e is RouterException.InvalidCredentials) {
            store.clearPassword()
            state.update { it.copy(password = "") }
        }
        endSession()
        // Сбрасываем данные другого роутера, чтобы после перелогина не мелькали чужие профили/маршруты.
        state.update {
            it.copy(
                phase = Phase.LOGIN, snapshot = null, devices = emptyList(), identities = emptyMap(), discovery = DiscoveryStatus.Idle, parental = null, routing = null, log = null, drops = emptyList(), sectionErrors = emptyMap(),
                error = text(e), busy = false, loginStep = null, saveState = SaveState.Idle, rebooting = false, demo = false, hint = null,
                sectionsBusy = emptySet(), deletingProfiles = emptySet(), writingParental = emptySet(), blockingDevices = emptySet(), blockingLeft = 0, blockErrors = emptyMap(), refreshing = false,
                certificateFingerprint = (e as? RouterException.CertificateChanged)?.fingerprint,
                loginRetryAt = retryAt, passwordTrouble = e is RouterException.InvalidCredentials || locked != null,
            )
        }
    }

    fun setForeground(value: Boolean) {
        val wasForeground = foreground
        foreground = value
        restartPolling()
        // Возврат на экран: данные могли устареть, а сессия — истечь; не ждём первого такта опроса.
        if (value && !wasForeground && client != null && System.currentTimeMillis() - state.value.updatedAt > 5_000) {
            session.launch { refresh() }
        }
    }

    private fun restartPolling() {
        pollJob?.cancel()
        if (!foreground || client == null) return
        pollJob = session.launch {
            while (isActive) {
                delay(15_000)
                refresh()
                if (System.currentTimeMillis() - lastLogRead >= LOG_POLL_MS) pollLog()
            }
        }
    }

    /** Кнопка «Обновить»: снимок и раздел открытой вкладки. */
    fun refreshNow(section: Section? = null) {
        if (state.value.refreshing) return
        session.launch {
            state.update { it.copy(refreshing = true) }
            val c = client
            // После выхода и нового входа поздний ответ не должен гасить индикатор уже новой сессии.
            try { refresh() } finally { if (client === c) state.update { it.copy(refreshing = false) } }
        }
        section?.let { load(it) }
    }

    private suspend fun refresh() {
        val c = client ?: return
        val generation = c.sessionGeneration
        val seq = blockSeq
        try {
            val snapshot = withContext(Dispatchers.IO) { c.snapshot() }
            if (client === c && blockSeq == seq) applySnapshot(snapshot)
        } catch (_: RouterException.SessionExpired) {
            relogin(c, generation)
        } catch (e: RouterException.CertificateChanged) {
            loginFailed(e)   // не опрашивать дальше чужой роутер; решение — на экране входа
        } catch (e: RouterException) {
            state.update { it.copy(banner = bannerAfterRefresh(text(e), it.banner)) }
        }
    }

    private suspend fun relogin(c: RouterApi, generation: Int) {
        val s = state.value
        if (s.password.isEmpty() && !s.demo) return loginFailed(RouterException.SessionExpired)
        val seq = blockSeq
        try {
            val snapshot = withContext(Dispatchers.IO) {
                c.reloginIfUnchanged(generation, s.username, s.password)
                c.snapshot()
            }
            if (client === c && blockSeq == seq) applySnapshot(snapshot)
        } catch (e: RouterException) {
            if (keepPollingAfterReloginFailure(e)) state.update { it.copy(banner = bannerAfterRefresh(text(e), it.banner)) } else loginFailed(e)
        }
    }

    /** Читает раздел для открытой вкладки; ошибка остаётся у раздела, чтобы экран мог предложить повтор. */
    fun load(section: Section, keepBanner: Boolean = false) {
        val c = client ?: return
        if (section == Section.PARENTAL && parentalWrites > 0) return   // запись сама перечитает состояние
        val writeSeq = parentalWriteSeq
        if (section == Section.LOG) lastLogRead = System.currentTimeMillis()
        session.launch {
            state.update {
                it.copy(sectionsBusy = it.sectionsBusy + section, sectionErrors = it.sectionErrors - section, routingProgress = if (section == Section.ROUTING) 0 else it.routingProgress)
            }
            try {
                val result: Any = recovering(c) {
                    when (section) {
                        Section.PARENTAL -> c.parentalControl()
                        Section.ROUTING -> c.routing { done -> if (client === c) state.update { it.copy(routingProgress = done) } }
                        Section.LOG -> readLog(c)
                    }
                }
                if (client !== c) return@launch
                reportSection(c, section, null)
                @Suppress("UNCHECKED_CAST")
                if (section == Section.LOG) (result as Pair<List<LogEntry>, LineStats?>).let { applyLog(it.first, it.second) }
                state.update {
                    val banner = if (keepBanner) it.banner else bannerAfterRefresh(null, it.banner)
                    @Suppress("UNCHECKED_CAST")
                    when (section) {
                        // Чтение идёт мимо очереди записей: если запись началась, пока оно шло, ответ мог застать
                        // промежуточное состояние (между двумя быстрыми переключениями) и затёр бы итог записи.
                        Section.PARENTAL -> it.copy(parental = if (parentalWrites == 0 && parentalWriteSeq == writeSeq) result as ParentalControl else it.parental, banner = banner)
                        Section.ROUTING -> it.copy(routing = result as Routing, banner = banner)
                        Section.LOG -> it.copy(banner = banner)
                    }
                }
            } catch (e: RouterException) {
                if (sessionLost(e)) return@launch
                reportSection(c, section, e)
                state.update { it.copy(sectionErrors = it.sectionErrors + (section to text(e))) }
            } finally {
                if (client === c) state.update { it.copy(sectionsBusy = it.sectionsBusy - section) }
            }
        }
    }

    /**
     * Читается ли раздел на этой модели: одно событие на раздел и исход за сессию. По ним видно, какие разделы
     * не работают на каких прошивках — и что чинить, чтобы поддержка модели была полной.
     */
    private fun reportSection(c: RouterApi, section: Section, e: RouterException?) {
        if (state.value.demo || !reportedSections.add("${section.name}:${e?.let(::loginFailureReason) ?: "ok"}")) return
        val model = state.value.snapshot?.model.orEmpty().ifEmpty { "unknown" }
        if (e == null) {
            Telemetry.event("section_loaded", mapOf("section" to section.name.lowercase(), "model" to model))
            return
        }
        Telemetry.event("section_failed", buildMap {
            put("section", section.name.lowercase())
            put("model", model)
            put("reason", loginFailureReason(e))
            c.lastRequest?.let { put("endpoint", it.endpoint); put("http", it.status) }
        })
    }

    fun loadParental(keepBanner: Boolean = false) = load(Section.PARENTAL, keepBanner)
    fun loadLog() = load(Section.LOG)

    /**
     * Пароль сети для QR-кода. Возвращается вызывающему и нигде не хранится: ни в [UiState], ни в истории.
     * Ошибка — текст для пользователя; потерянную сессию разбирает экран входа.
     */
    suspend fun wifiCredentials(network: WifiNetwork): Result<WifiCredentials> {
        val c = client ?: return Result.failure(IllegalStateException(text(RouterException.SessionExpired)))
        return try {
            Result.success(recovering(c) { c.wifiCredentials(network) })
        } catch (e: RouterException) {
            sessionLost(e)
            Result.failure(IllegalStateException(text(e)))
        }
    }

    /**
     * Запись родительского контроля с мгновенным откликом. Откатывается только изменённое поле, а ответ роутера
     * применяется после последней из параллельных записей, чтобы соседние переключатели не прыгали.
     */
    private fun writeParental(
        key: Int, optimistic: (ParentalControl) -> ParentalControl, rollback: (ParentalControl) -> ParentalControl,
        applied: (ParentalControl) -> Boolean, event: String = "parental_toggled", op: (RouterApi) -> Unit,
    ) {
        val c = client ?: return
        writing[key] = (writing[key] ?: 0) + 1
        parentalWriteSeq++
        state.update { it.copy(parental = it.parental?.let(optimistic), writingParental = writing.keys.toSet()) }
        parentalWrites++
        session.launch {
            try {
                // Итог записи учитывается внутри очереди: после её освобождения продолжения двух записей могут
                // вернуться на главный поток в обратном порядке, и последним лёг бы ответ более ранней записи.
                parentalQueue.withLock {
                    val pc = try { recovering(c) { op(c); c.parentalControl() } } catch (e: RouterException) { parentalWrites--; throw e }
                    parentalWrites--
                    writeError = null
                    if (parentalWrites == 0) {
                        state.update { it.copy(parental = pc, banner = bannerAfterRefresh(null, it.banner)) }
                        // Роутер ответил «успех», но в профиле прежнее значение: переключатель вернётся назад, и надо сказать почему.
                        if (!applied(pc)) reportNotApplied(event)
                    }
                }
                Telemetry.event(event)
            } catch (e: RouterException) {
                if (sessionLost(e)) return@launch
                writeError = text(e)
                state.update { it.copy(parental = it.parental?.let(rollback), banner = text(e)) }
                loadParental(keepBanner = true)
            } finally {
                // После конца сессии карта уже очищена; новая сессия чужие счётчики не наследует.
                if (client === c) {
                    val left = (writing[key] ?: 1) - 1
                    if (left > 0) writing[key] = left else writing.remove(key)
                    state.update { it.copy(writingParental = writing.keys.toSet()) }
                }
            }
        }
    }

    private fun reportNotApplied(operation: String) {
        val message = text(RouterException.NotApplied)
        writeError = message
        Telemetry.event("write_ignored", mapOf("operation" to operation, "model" to state.value.snapshot?.model.orEmpty().ifEmpty { "unknown" }))
        state.update { it.copy(banner = message) }
    }

    fun setParentalEnabled(on: Boolean) =
        writeParental(PARENTAL_ALL, { it.copy(enabled = on) }, { it.copy(enabled = !on) }, { it.enabled == on }) { it.setParentalEnabled(on) }

    /** Чинит профиль, в котором нечего запрещать: добавляет в него запрет всех портов. */
    fun blockAllInProfile(index: Int) = writeParental(
        index, { it.withProfileScope(index, ProfileScope.ALL) }, { it.withProfileScope(index, ProfileScope.NOTHING) },
        { pc -> pc.profile(index)?.scope == ProfileScope.ALL }, "profile_fixed",
    ) { it.blockAllInProfile(index) }

    fun setProfileEnabled(index: Int, on: Boolean) =
        writeParental(index, { it.withProfileEnabled(index, on) }, { it.withProfileEnabled(index, !on) }, { pc -> pc.profile(index)?.enabled == on }) { it.setProfileEnabled(index, on) }

    /** Результат хранится здесь, а не в колбэках диалога: иначе после поворота экрана ответ уйдёт в уничтоженный экран. */
    fun saveProfile(index: Int?, name: String, macs: List<String>, days: List<String>, timeRangeList: String, enabled: Boolean, blockAll: Boolean = true) {
        if (state.value.saveState == SaveState.InFlight) return
        val c = client ?: return state.update { it.copy(saveState = SaveState.Failed(text(RouterException.SessionExpired))) }
        state.update { it.copy(saveState = SaveState.InFlight) }
        parentalWriteSeq++
        val actionAt = actionStarted()
        session.launch {
            try {
                // Создание не повторяем автоматически: при 504 профиль мог уже создаться, и повтор сделал бы дубль.
                parentalQueue.withLock { recovering(c, retry = index != null) { c.saveProfile(index, name, macs, days, timeRangeList, enabled, blockAll) } }
            } catch (e: RouterException) {
                if (!sessionLost(e)) state.update { it.copy(saveState = SaveState.Failed(text(e))) }   // диалог открыт, можно повторить
                return@launch
            }
            // Запись прошла. Ошибку перечитывания не показываем в диалоге, иначе повтор создаст дубль.
            writeError = null
            state.update { it.copy(saveState = SaveState.Done) }
            Telemetry.event("profile_saved", mapOf("mode" to if (index == null) "created" else "updated", "devices" to macs.size, "days" to days.size, "overnight" to (if (isOvernight(timeRangeList.split(","))) 1 else 0), "block_all" to (if (blockAll) 1 else 0)))
            breaks.tryEmit(AdBreakEvent(AdBreak.CHANGE_SAVED, actionAt))
            loadParental(keepBanner = true)
        }
    }

    /** Редактор открыт или закрыт: результат прошлого сохранения ему уже не относится. Не трогает идущую запись. */
    fun resetSaveState() = state.update { if (it.saveState == SaveState.InFlight) it else it.copy(saveState = SaveState.Idle) }

    fun deleteProfile(index: Int) {
        val c = client ?: return
        if (index in state.value.deletingProfiles) return
        state.update { it.copy(deletingProfiles = it.deletingProfiles + index) }
        parentalWriteSeq++
        val actionAt = actionStarted()
        session.launch {
            try {
                val pc = parentalQueue.withLock { recovering(c) { c.deleteProfile(index); c.parentalControl() } }
                writeError = null
                Telemetry.event("profile_deleted")
                breaks.tryEmit(AdBreakEvent(AdBreak.CHANGE_SAVED, actionAt))
                state.update { it.copy(parental = pc, banner = bannerAfterRefresh(null, it.banner)) }
            } catch (e: RouterException) {
                if (sessionLost(e)) return@launch
                writeError = text(e)
                state.update { it.copy(banner = text(e)) }
                loadParental(keepBanner = true)
            } finally {
                if (client === c) state.update { it.copy(deletingProfiles = it.deletingProfiles - index) }
            }
        }
    }

    fun reboot() {
        val c = client ?: return
        if (state.value.rebooting) return
        state.update { it.copy(rebooting = true) }
        val actionAt = actionStarted()
        session.launch {
            try {
                recovering(c, retry = false) { c.reboot() }
                rebootNoticeUntil = System.currentTimeMillis() + REBOOT_WAIT_MS
                state.update { it.copy(banner = getApplication<Application>().getString(R.string.banner_rebooting)) }
                Telemetry.event("router_rebooted")
                breaks.tryEmit(AdBreakEvent(AdBreak.REBOOT, actionAt))
                // Пока роутер перезагружается, повторная команда только запутает: кнопка ждёт, как и баннер.
                delay(REBOOT_WAIT_MS)
            } catch (e: RouterException) {
                if (sessionLost(e)) return@launch
                writeError = text(e)
                state.update { it.copy(banner = text(e)) }
            } finally {
                if (client === c) state.update { it.copy(rebooting = false) }
            }
        }
    }

    fun logout() {
        val s = state.value
        Telemetry.event(if (s.demo) "demo_closed" else "logout")
        val c = client
        endSession()
        // Из демо-режима выходим без последствий для настоящего входа: сохранённый пароль остаётся.
        if (!s.demo) store.clearPassword()
        state.update {
            it.copy(
                phase = Phase.LOGIN, password = if (s.demo) it.password else "", snapshot = null, devices = emptyList(), identities = emptyMap(), discovery = DiscoveryStatus.Idle, parental = null, routing = null,
                log = null, drops = emptyList(), sectionErrors = emptyMap(), saveState = SaveState.Idle, rebooting = false, banner = null, error = null, demo = false, hint = null,
                sectionsBusy = emptySet(), deletingProfiles = emptySet(), writingParental = emptySet(), blockingDevices = emptySet(), blockingLeft = 0, blockErrors = emptyMap(), refreshing = false,
            )
        }
        if (c != null && !s.demo) viewModelScope.launch(Dispatchers.IO) { c.logout() }
    }
}

/** Поля ответа `getBasicInformation` для аналитики: код, JSON ли это и имена полей (значения не берутся). */
internal fun basicParams(t: BasicTrace): Map<String, Any> = mapOf("basic_http" to t.status, "basic_json" to if (t.json) "yes" else "no", "basic_keys" to t.keys.ifEmpty { "-" })

/**
 * Что за роутер и как он подключён — для события router_connected: тип линии, сети Wi-Fi, наличие гостевой сети и
 * статистики DSL. Без имён сетей, адресов и устройств.
 */
internal fun routerDetails(s: RouterSnapshot): Map<String, Any> = buildMap {
    put("link", s.linkType.ifEmpty { "unknown" }.take(30))
    if (s.encapsulation.isNotEmpty()) put("encap", s.encapsulation.take(30))
    put("internet", if (s.internetUp) "up" else "down")
    put("wifi_n", s.wifi.size)
    put("wifi_on", s.wifi.count { it.enabled })
    put("bands", s.wifi.map { it.band.name.lowercase() }.distinct().sorted().joinToString(",").ifEmpty { "-" })
    put("guest", if (s.wifi.any { it.guest }) "yes" else "no")
    put("devices_n", s.devices.size)
    put("dsl", if (s.downKbps > 0 || s.upKbps > 0) "yes" else "no")
}
