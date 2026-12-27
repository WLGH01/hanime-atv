package me.hanime.atv.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.hanime.atv.BuildConfig
import me.hanime.atv.HanimeApp
import me.hanime.atv.data.ApkInstaller
import me.hanime.atv.data.CloudflareError
import me.hanime.atv.data.FavoritePage
import me.hanime.atv.data.HanimeCard
import me.hanime.atv.data.HanimeRepository
import me.hanime.atv.data.HistoryItem
import me.hanime.atv.data.HomePage
import me.hanime.atv.data.HttpError
import me.hanime.atv.data.LocalStore
import me.hanime.atv.data.LoginResult
import me.hanime.atv.data.PhoneLoginServer
import me.hanime.atv.data.PhoneLoginState
import me.hanime.atv.data.SearchFilter
import me.hanime.atv.data.SearchPage
import me.hanime.atv.data.SortOption
import me.hanime.atv.data.SubscriptionsPage
import me.hanime.atv.data.UpdateChecker
import me.hanime.atv.data.UpdateInfo
import me.hanime.atv.data.UpdateState
import me.hanime.atv.data.UserInfo
import me.hanime.atv.data.VideoDetail
import me.hanime.atv.data.apkFileName
import me.hanime.atv.data.InstallRoute
import me.hanime.atv.data.installRoutes
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

sealed interface Screen {
    data object Home : Screen
    data object Discover : Screen
    data object Search : Screen
    data object Favorites : Screen
    data object History : Screen
    data object Settings : Screen
    data object Login : Screen
    data object Subscriptions : Screen
    data class Detail(val code: String) : Screen
    data class Player(val code: String) : Screen
}

sealed interface Loadable<out T> {
    data object Idle : Loadable<Nothing>
    data object Loading : Loadable<Nothing>
    data class Success<T>(val data: T) : Loadable<T>
    data class Failure(val message: String) : Loadable<Nothing>
}

fun Throwable.toUserMessage(): String = when (this) {
    is UnknownHostException -> "网络无法解析域名，请检查电视网络或 DNS 设置"
    is SocketTimeoutException -> "连接超时，请检查网络后重试"
    is CloudflareError -> "触发了站点的 Cloudflare 验证，请稍后重试或切换网络"
    is HttpError -> when (code) {
        403 -> "访问被拒绝（403），可能被 Cloudflare 拦截"
        404 -> "内容不存在（404）"
        419 -> "登录页已过期（419），请重试"
        in 500..599 -> "服务器异常（$code），请稍后再试"
        else -> "请求失败（$code）"
    }
    is IOException -> "网络异常：${message ?: "连接失败"}"
    else -> message ?: "未知错误"
}

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as HanimeApp
    private val repository: HanimeRepository = app.repository
    private val store: LocalStore = app.store
    private val updateChecker = UpdateChecker(app.client.httpClient)

    val versionName: String = BuildConfig.VERSION_NAME

    // ------------------------------------------------------------ 导航

    var backStack by mutableStateOf(listOf<Screen>(Screen.Home))
        private set

    val screen: Screen get() = backStack.last()

    fun navigate(target: Screen) {
        if (target == screen) return
        backStack = backStack + target
    }

    fun goBack() {
        if (backStack.size > 1) {
            backStack = backStack.dropLast(1)
            if (screen is Screen.Home && homeState !is Loadable.Success) loadHome()
        }
    }

    fun navigateToTopLevel(target: Screen) {
        backStack = if (target == Screen.Home) listOf(Screen.Home) else listOf(Screen.Home, target)
    }

    fun goHome() {
        backStack = listOf(Screen.Home)
        if (homeState !is Loadable.Success) loadHome()
    }

    // ------------------------------------------------------------ 首页

    var homeState by mutableStateOf<Loadable<HomePage>>(Loadable.Idle)
        private set

    fun loadHome(force: Boolean = false) {
        if (!force && homeState is Loadable.Loading) return
        if (!force && homeState is Loadable.Success) {
            refreshUserSilently()
            return
        }
        homeState = Loadable.Loading
        viewModelScope.launch {
            runCatching { repository.loadHome() }
                .onSuccess { page ->
                    homeState = Loadable.Success(page)
                    page.user?.let { user = it }
                }
                .onFailure { homeState = Loadable.Failure(it.toUserMessage()) }
        }
    }

    private fun refreshUserSilently() {
        viewModelScope.launch {
            runCatching { repository.verifyLogin() }.onSuccess { user = it ?: user }
        }
    }

    // ------------------------------------------------------------ 浏览 / 筛选

    var filter by mutableStateOf(SearchFilter())
        private set

    var browseState by mutableStateOf<Loadable<SearchPage>>(Loadable.Idle)
        private set

    var browsePage by mutableStateOf(0)
        private set

    var browseLoadingMore by mutableStateOf(false)
        private set

    var searchQuery by mutableStateOf("")
        private set

    var searchHistory by mutableStateOf(store.searchHistory)
        private set

    fun onSearchInput(text: String) {
        searchQuery = text
    }

    fun clearSearchHistory() {
        store.searchHistory = emptyList()
        searchHistory = store.searchHistory
    }

    fun removeSearchHistory(keyword: String) {
        store.searchHistory = store.searchHistory.filterNot { it == keyword }
        searchHistory = store.searchHistory
    }

    /** 直接按关键词搜索，并跳到"分类/结果"页 */
    fun openQuery(query: String) {
        val q = query.trim()
        if (q.isBlank()) return
        applyFilter(filter.copy(query = q, genre = null, tags = emptyList()))
        if (screen != Screen.Discover) navigate(Screen.Discover)
    }

    /** 详情页点击标签：切到分类页并只筛这个标签 */
    fun openTag(tag: String) {
        val value = tag.removePrefix("#").trim()
        if (value.isBlank()) return
        applyFilter(filter.copy(query = "", genre = null, tags = listOf(value)))
        if (screen != Screen.Discover) navigate(Screen.Discover)
    }

    /** 首页/搜索里的类型入口 */
    fun openGenre(genre: String?) {
        applyFilter(filter.copy(query = "", tags = emptyList(), genre = genre))
        if (screen != Screen.Discover) navigate(Screen.Discover)
    }

    /**
     * 应用筛选条件。reset=true 表示从第一页重新拉取。
     * 关键词搜索会写入搜索历史。
     */
    fun applyFilter(newFilter: SearchFilter, reset: Boolean = true) {
        val changed = newFilter != filter
        filter = newFilter
        if (newFilter.query.isNotBlank()) {
            store.addSearchHistory(newFilter.query)
            searchHistory = store.searchHistory
            searchQuery = newFilter.query
        }
        if (!reset && !changed && browseState is Loadable.Success) return
        if (newFilter.isDefault && newFilter.query.isBlank() && newFilter.tags.isEmpty()) {
            // 什么都没有选时，默认展示"最新上传"
        }
        browsePage = 0
        browseState = Loadable.Loading
        viewModelScope.launch {
            val page = runCatching { repository.search(newFilter, 1) }
            page.onSuccess {
                browsePage = 1
                browseState = Loadable.Success(it)
            }.onFailure { browseState = Loadable.Failure(it.toUserMessage()) }
        }
    }

    /** 在当前筛选上做增量修改（例如只换排序） */
    fun quickFilter(transform: (SearchFilter) -> SearchFilter) {
        applyFilter(transform(filter))
    }

    fun setSort(sort: SortOption) = quickFilter { it.copy(sort = sort) }

    fun toggleTagFilter(tag: String) {
        val tags = filter.tags.toMutableList()
        if (tags.contains(tag)) tags.remove(tag) else tags.add(tag)
        applyFilter(filter.copy(tags = tags))
    }

    fun clearFilter() = applyFilter(SearchFilter())

    fun browseMore() {
        val current = (browseState as? Loadable.Success)?.data ?: return
        if (!current.hasNext || browseLoadingMore) return
        browseLoadingMore = true
        val nextFilter = filter
        viewModelScope.launch {
            val next = browsePage + 1
            runCatching { repository.search(nextFilter, next) }
                .onSuccess { page ->
                    browsePage = next
                    browseState = Loadable.Success(
                        page.copy(items = (current.items + page.items).distinctBy { it.code }),
                    )
                }
                .onFailure { showToast(it.toUserMessage()) }
            browseLoadingMore = false
        }
    }

    // 兼容旧搜索页的只读别名（新界面直接使用 browseState / filter）
    val searchState: Loadable<SearchPage> get() = browseState
    val searchPage: Int get() = browsePage
    val searchLoadingMore: Boolean get() = browseLoadingMore
    val currentGenre: String? get() = filter.genre

    fun search(query: String = searchQuery, genre: String? = currentGenre, reset: Boolean = true) {
        applyFilter(filter.copy(query = query.trim(), genre = genre), reset = reset)
    }

    fun searchMore() = browseMore()

    // ------------------------------------------------------------ 详情

    var detailState by mutableStateOf<Loadable<VideoDetail>>(Loadable.Idle)
        private set
    var detailCode by mutableStateOf<String?>(null)
        private set

    fun openDetail(code: String) {
        navigate(Screen.Detail(code))
        loadDetail(code)
    }

    fun loadDetail(code: String, force: Boolean = false) {
        if (!force && detailCode == code && detailState is Loadable.Success) return
        detailCode = code
        detailState = Loadable.Loading
        viewModelScope.launch {
            runCatching { repository.loadVideo(code) }
                .onSuccess { detailState = Loadable.Success(it) }
                .onFailure { detailState = Loadable.Failure(it.toUserMessage()) }
        }
    }

    fun retryDetail() {
        detailCode?.let { loadDetail(it, force = true) }
    }

    // ------------------------------------------------------------ 播放

    var playingVideo by mutableStateOf<VideoDetail?>(null)
        private set

    fun play(video: VideoDetail) {
        if (video.sources.isEmpty()) {
            showToast("没有解析到可播放的视频地址")
            return
        }
        playingVideo = video
        navigate(Screen.Player(video.code))
    }

    fun playCode(code: String) {
        val cached = (detailState as? Loadable.Success)?.data?.takeIf { it.code == code }
        if (cached != null) {
            play(cached)
        } else {
            viewModelScope.launch {
                runCatching { repository.loadVideo(code) }
                    .onSuccess { play(it) }
                    .onFailure { showToast(it.toUserMessage()) }
            }
        }
    }

    fun saveProgress(video: VideoDetail, positionMs: Long, durationMs: Long) {
        if (positionMs <= 5_000L) return
        store.upsertHistory(
            HistoryItem(
                code = video.code,
                title = video.title,
                cover = video.cover,
                positionMs = positionMs,
                durationMs = durationMs,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        history = store.history()
    }

    fun resumePosition(code: String): Long = store.historyFor(code)?.positionMs ?: 0L

    // ------------------------------------------------------------ 账号

    var user by mutableStateOf<UserInfo?>(store.user)
        private set
    var loginBusy by mutableStateOf(false)
        private set
    var loginError by mutableStateOf<String?>(null)
        private set

    val isLoggedIn: Boolean get() = user != null

    /** 登录成功后要自动跳转的页面（例如在导航栏点「订阅」时被要求登录） */
    private var pendingScreenAfterLogin: Screen? = null

    fun openLogin(afterLogin: Screen? = null) {
        pendingScreenAfterLogin = afterLogin
        loginError = null
        navigate(Screen.Login)
    }

    /** 登录页打开时自动开始手机扫码配对 */
    fun ensurePhoneServer() {
        if (phoneLogin.active) return
        startPhoneLogin()
    }

    private fun onLoginSuccess(result: LoginResult.Success, close: Boolean = true) {
        user = result.user
        loginError = null
        showToast("登录成功：${result.user.name}")
        homeState = Loadable.Idle
        loadHome()
        if (close) {
            val target = screen
            if (target is Screen.Login) goBack()
        }
        favoritesState = Loadable.Idle
        subscriptionsState = Loadable.Idle
        // 用户是从「收藏 / 订阅」入口被要求登录的，登录完成后直接送过去
        val after = pendingScreenAfterLogin
        pendingScreenAfterLogin = null
        if (after != null && screen != after) navigateToTopLevel(after)
    }

    fun loginWithPassword(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) {
            loginError = "请输入邮箱和密码"
            return
        }
        if (loginBusy) return
        loginBusy = true
        loginError = null
        viewModelScope.launch {
            val result = runCatching { repository.loginWithPassword(email.trim(), password) }
                .getOrElse { LoginResult.Failure(it.toUserMessage()) }
            loginBusy = false
            when (result) {
                is LoginResult.Success -> onLoginSuccess(result)
                is LoginResult.Failure -> loginError = result.message
            }
        }
    }

    fun loginWithCookieString(raw: String) {
        if (raw.isBlank()) {
            loginError = "请粘贴 Cookie"
            return
        }
        if (loginBusy) return
        loginBusy = true
        loginError = null
        viewModelScope.launch {
            val result = runCatching { repository.loginWithCookieString(raw) }
                .getOrElse { LoginResult.Failure(it.toUserMessage()) }
            loginBusy = false
            when (result) {
                is LoginResult.Success -> onLoginSuccess(result)
                is LoginResult.Failure -> loginError = result.message
            }
        }
    }

    /** WebView 登录完成后调用：把 cookie 同步到网络层并验证 */
    fun onWebViewLoginFinished(close: Boolean = false) {
        if (loginBusy) return
        loginBusy = true
        loginError = null
        viewModelScope.launch {
            repository.importWebViewCookies()
            val info = runCatching { repository.verifyLogin() }.getOrNull()
            loginBusy = false
            val cached = info ?: repository.cachedUser()
            if (cached != null) {
                onLoginSuccess(LoginResult.Success(cached), close = close)
            } else {
                loginError = "还没有检测到登录状态，请完成登录后再点此按钮"
            }
        }
    }

    fun logout() {
        viewModelScope.launch {
            repository.logout()
            user = null
            favorites = emptyList()
            favoritesState = Loadable.Idle
            subscriptionsState = Loadable.Idle
            showToast("已退出登录")
        }
    }

    // ------------------------------------------------------------ 手机扫码登录

    var phoneLogin by mutableStateOf(PhoneLoginState())
        private set

    private var phoneServer: PhoneLoginServer? = null
    private var phoneTimeoutJob: kotlinx.coroutines.Job? = null

    fun startPhoneLogin() {
        if (phoneLogin.active) return
        phoneLogin = PhoneLoginState(active = true, status = "正在启动局域网服务…")
        viewModelScope.launch {
            val server = withContext(Dispatchers.IO) {
                runCatching { PhoneLoginServer.create(repository) }.getOrNull()
            }
            if (server == null) {
                phoneLogin = PhoneLoginState(
                    active = false,
                    error = "无法启动局域网服务，请检查电视网络后重试",
                    status = "启动失败",
                )
                return@launch
            }
            val url = server.pairingUrl
            if (url == null) {
                runCatching { server.stop() }
                phoneLogin = PhoneLoginState(
                    active = false,
                    error = "没有检测到局域网 IP，请确认电视已连接 Wi-Fi 或网线",
                    status = "未联网",
                )
                return@launch
            }
            server.onStatus = { text ->
                viewModelScope.launch { phoneLogin = phoneLogin.copy(status = text) }
            }
            server.onSuccess = { info ->
                viewModelScope.launch {
                    phoneLogin = phoneLogin.copy(finished = true, status = "登录成功：${info.name}")
                    stopPhoneServer(keepState = true)
                    onLoginSuccess(LoginResult.Success(info))
                }
            }
            phoneServer = server
            phoneLogin = PhoneLoginState(
                active = true,
                url = url,
                status = "请用手机扫描二维码",
            )
            // 二维码/配对页只在需要时短暂开放，5 分钟无操作自动关闭
            phoneTimeoutJob?.cancel()
            phoneTimeoutJob = viewModelScope.launch {
                kotlinx.coroutines.delay(5 * 60 * 1000L)
                if (phoneLogin.active && !phoneLogin.finished) {
                    stopPhoneServer(keepState = false)
                    showToast("扫码登录已超时，需要时请重新打开登录页")
                }
            }
        }
    }

    fun cancelPhoneLogin() {
        stopPhoneServer(keepState = false)
        phoneLogin = PhoneLoginState()
    }

    private fun stopPhoneServer(keepState: Boolean) {
        phoneTimeoutJob?.cancel()
        phoneTimeoutJob = null
        val server = phoneServer
        phoneServer = null
        if (server != null) {
            viewModelScope.launch(Dispatchers.IO) { runCatching { server.stop() } }
        }
        if (!keepState) phoneLogin = PhoneLoginState()
    }

    override fun onCleared() {
        stopPhoneServer(keepState = true)
        super.onCleared()
    }

    /** 收藏（点赞）当前视频 */
    fun toggleFavorite(video: VideoDetail) {
        if (!isLoggedIn) {
            openLogin()
            return
        }
        viewModelScope.launch {
            runCatching {
                repository.like(video.code, video.csrf, user?.id, positive = true)
            }
                .onSuccess { showToast("已收藏") }
                .onFailure { showToast(it.toUserMessage()) }
        }
    }

    /** 加入稍后再看 */
    fun addToWatchLater(video: VideoDetail) {
        if (!isLoggedIn) {
            openLogin()
            return
        }
        viewModelScope.launch {
            runCatching {
                repository.saveToWatchLater(video.code, video.csrf, user?.id, checked = true)
            }
                .onSuccess { showToast("已加入稍后再看") }
                .onFailure { showToast(it.toUserMessage()) }
        }
    }

    // ------------------------------------------------------------ 收藏 / 列表

    var favoritesState by mutableStateOf<Loadable<FavoritePage>>(Loadable.Idle)
        private set
    var favorites by mutableStateOf<List<HanimeCard>>(emptyList())
        private set
    var favoritePage by mutableStateOf(0)
        private set

    fun loadFavorites(force: Boolean = false) {
        val id = user?.id ?: run {
            favoritesState = Loadable.Failure("登录后可查看收藏")
            return
        }
        if (!force && favoritesState is Loadable.Success) return
        favoritesState = Loadable.Loading
        viewModelScope.launch {
            runCatching { repository.loadFavorites(id, 1) }
                .onSuccess {
                    favoritePage = 1
                    favorites = it.items
                    favoritesState = Loadable.Success(it)
                }
                .onFailure { favoritesState = Loadable.Failure(it.toUserMessage()) }
        }
    }

    fun favoritesMore() {
        val data = (favoritesState as? Loadable.Success)?.data ?: return
        if (!data.hasNext) return
        val id = user?.id ?: return
        viewModelScope.launch {
            runCatching { repository.loadFavorites(id, favoritePage + 1) }
                .onSuccess {
                    favoritePage += 1
                    favorites = (favorites + it.items).distinctBy { c -> c.code }
                    favoritesState = Loadable.Success(it.copy(items = favorites))
                }
        }
    }

    // ------------------------------------------------------------ 订阅作者

    var subscriptionsState by mutableStateOf<Loadable<SubscriptionsPage>>(Loadable.Idle)
        private set
    var subscriptionsLoadingMore by mutableStateOf(false)
        private set
    private var subscriptionsPage = 0

    /** 拉取站点 `/subscriptions`：已订阅作者 + 他们的最新作品 */
    fun loadSubscriptions(force: Boolean = false) {
        if (!isLoggedIn) {
            subscriptionsState = Loadable.Failure("登录后可查看订阅作者的作品")
            return
        }
        if (!force && subscriptionsState is Loadable.Loading) return
        if (!force && subscriptionsState is Loadable.Success) return
        subscriptionsState = Loadable.Loading
        viewModelScope.launch {
            runCatching { repository.loadSubscriptions(1) }
                .onSuccess { page ->
                    if (page.needsLogin) {
                        // 本地还有用户缓存，但站点会话已过期
                        subscriptionsState = Loadable.Failure("登录状态已失效，请在「登录」页重新登录")
                    } else {
                        subscriptionsPage = 1
                        subscriptionsState = Loadable.Success(page)
                    }
                }
                .onFailure { subscriptionsState = Loadable.Failure(it.toUserMessage()) }
        }
    }

    fun subscriptionsMore() {
        val data = (subscriptionsState as? Loadable.Success)?.data ?: return
        if (!data.hasNext || subscriptionsLoadingMore) return
        subscriptionsLoadingMore = true
        viewModelScope.launch {
            val next = subscriptionsPage + 1
            runCatching { repository.loadSubscriptions(next) }
                .onSuccess { page ->
                    subscriptionsPage = next
                    subscriptionsState = Loadable.Success(
                        page.copy(
                            // 作者列表只在第一页给出，加载更多时保留
                            artists = if (page.artists.isNotEmpty()) page.artists else data.artists,
                            items = (data.items + page.items).distinctBy { it.code },
                        ),
                    )
                }
                .onFailure { showToast(it.toUserMessage()) }
            subscriptionsLoadingMore = false
        }
    }

    // ------------------------------------------------------------ 历史

    var history by mutableStateOf(store.history())
        private set

    fun removeHistory(code: String) {
        store.removeHistory(code)
        history = store.history()
    }

    fun clearHistory() {
        store.clearHistory()
        history = emptyList()
    }

    // ------------------------------------------------------------ 界面缩放

    var uiScale by mutableStateOf(store.uiScale)
        private set

    fun applyUiScale(value: Float) {
        val clamped = value.coerceIn(0.8f, 1.25f)
        uiScale = clamped
        store.uiScale = clamped
    }

    // ------------------------------------------------------------ 应用内更新

    var updateState by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set
    var showUpdateDialog by mutableStateOf(false)
        private set

    /** 弹窗里展示的一行引导/错误文案（安装包丢失、需要授权、安装器拉起失败等） */
    var installHint by mutableStateOf<String?>(null)
        private set

    /** 部分电视已授权仍返回 false。只用预检结果选择安装入口，由系统最终校验。 */
    var installPermissionConfirmed by mutableStateOf(false)
        private set

    /** 仅用户主动进入授权设置并成功授权后自动继续一次。 */
    private var awaitingPermission by store::awaitingInstallPermission
    private var autoInstall = false
    private var lastRoute: InstallRoute? = null
    private val updatesDir = File(app.cacheDir, "updates")
    private var installSession: Int? = null
    var preparingInstall by mutableStateOf(false)
        private set

    fun maybeAutoCheckUpdate() {
        if (BuildConfig.DEBUG || updateState !is UpdateState.Idle) return
        val saved = store.downloadedUpdate
        if (saved == null) {
            if (System.currentTimeMillis() - store.lastUpdateCheck >= 6 * 60 * 60 * 1000L) checkUpdate(silent = true)
            return
        }
        // 进入系统设置或安装器时，低内存电视可能回收应用进程。
        updateState = UpdateState.Checking
        viewModelScope.launch {
            val ready = withContext(Dispatchers.IO) {
                runCatching {
                    val info = UpdateChecker.parseManifest(JSONObject(saved))
                    val file = File(updatesDir, apkFileName(info))
                    ApkInstaller.verify(app, file, info)
                    UpdateState.Ready(info, file)
                }.getOrNull()
            }
            if (ready == null) {
                store.downloadedUpdate = null
                awaitingPermission = false
                updateState = UpdateState.Idle
                checkUpdate(silent = true)
            } else {
                installPermissionConfirmed = ApkInstaller.canRequestInstall(app)
                autoInstall = awaitingPermission && installPermissionConfirmed
                showUpdateDialog = awaitingPermission
                awaitingPermission = false
                updateState = ready
                if (!showUpdateDialog && System.currentTimeMillis() - store.lastUpdateCheck >= 6 * 60 * 60 * 1000L) {
                    checkUpdate(silent = true)
                }
            }
        }
    }

    fun checkUpdate(silent: Boolean = false) {
        if (BuildConfig.DEBUG) {
            if (!silent) showToast("调试版无法覆盖安装正式包，请使用正式版检查更新")
            return
        }
        val previous = updateState
        if (previous is UpdateState.Downloading) {
            if (!silent) openUpdateDialog()
            return
        }
        if (previous is UpdateState.Checking || preparingInstall) return
        updateState = UpdateState.Checking
        viewModelScope.launch {
            val info = runCatching { updateChecker.latest(versionName, BuildConfig.VERSION_CODE) }.getOrElse {
                updateState = previous
                if (!silent) showToast("检查更新失败：${it.toUserMessage()}")
                return@launch
            }
            store.lastUpdateCheck = System.currentTimeMillis()
            installHint = null
            updateState = when {
                info == null -> {
                    if (!silent) showToast("已是最新版本（$versionName）")
                    UpdateState.Idle
                }
                silent && info.version == store.skippedVersion -> UpdateState.Idle
                previous is UpdateState.Ready && previous.info.sha256 == info.sha256 &&
                    previous.file.isFile -> previous
                else -> UpdateState.Available(info)
            }
            if (updateState !is UpdateState.Ready) store.downloadedUpdate = null
            if (updateInfoOrNull() != null && !(silent && updateState === previous)) showUpdateDialog = true
        }
    }

    fun dismissUpdateDialog() {
        awaitingPermission = false
        autoInstall = false
        clearInstallSession()
        showUpdateDialog = false
        installHint = null
    }

    fun skipUpdate() {
        val info = (updateState as? UpdateState.Available)?.info
        if (info != null) store.skippedVersion = info.version
        showUpdateDialog = false
        updateState = UpdateState.Idle
    }

    fun openUpdateDialog() {
        if (updateInfoOrNull() != null) showUpdateDialog = true
    }

    fun downloadUpdate() {
        val info = when (val state = updateState) {
            is UpdateState.Available -> state.info
            is UpdateState.Failed -> state.info
            else -> return
        }
        val url = info.apkUrl
        if (url.isNullOrBlank()) {
            ApkInstaller.openReleasePage(app, info.pageUrl)
            showUpdateDialog = false
            return
        }
        val target = File(updatesDir, apkFileName(info))
        installHint = null
        awaitingPermission = false
        lastRoute = null
        autoInstall = showUpdateDialog
        updateState = UpdateState.Downloading(info, 0f, 0L)
        viewModelScope.launch {
            var lastPercent = -1
            val result = runCatching {
                app.client.download(url, target) { read, total ->
                    val size = if (total > 0) total else info.apkSize
                    val fraction = if (size > 0) read.toFloat() / size else 0f
                    val percent = (fraction * 100).toInt()
                    if (percent != lastPercent) {
                        lastPercent = percent
                        updateState = UpdateState.Downloading(info, fraction.coerceIn(0f, 1f), read)
                    }
                }
                withContext(Dispatchers.IO) {
                    val code = ApkInstaller.verify(app, target, info)
                    updatesDir.listFiles()?.filter { it != target && it.extension == "apk" }?.forEach { it.delete() }
                    JSONObject().put("schema", 1).put("package_name", app.packageName)
                        .put("version_name", info.version).put("version_code", code)
                        .put("size", info.apkSize).put("sha256", info.sha256)
                        .put("download_url", url).toString()
                }
            }
            result.onSuccess {
                store.downloadedUpdate = it
                installPermissionConfirmed = ApkInstaller.canRequestInstall(app)
                updateState = UpdateState.Ready(info, target)
                if (!showUpdateDialog) showToast("更新包已验证，可在设置中继续安装")
            }.onFailure {
                autoInstall = false
                updateState = UpdateState.Failed(info, it.toUserMessage())
                showToast("更新失败：${it.toUserMessage()}")
            }
        }
    }

    fun installIfPending(context: Context) {
        if (!autoInstall || !showUpdateDialog) return
        autoInstall = false
        installUpdate(context)
    }

    fun openInstallSettings(context: Context) {
        if (preparingInstall || updateState !is UpdateState.Ready) return
        lastRoute = null
        awaitingPermission = ApkInstaller.openInstallPermissionSettings(context)
        installHint = if (awaitingPermission) "请允许 Hanime ATV 安装未知应用，然后返回"
        else "请在电视安全设置中允许安装未知应用，或保存安装包手动安装"
    }

    fun installUpdate(context: Context, backup: Boolean = false) {
        if (preparingInstall) return
        val ready = updateState as? UpdateState.Ready ?: return
        val apk = ready.file
        showUpdateDialog = true
        autoInstall = false
        if (!apk.isFile || apk.length() != ready.info.apkSize) {
            installHint = "安装包已丢失或不完整，请重新下载"
            store.downloadedUpdate = null
            updateState = UpdateState.Available(ready.info)
            return
        }
        installPermissionConfirmed = ApkInstaller.canRequestInstall(app)
        awaitingPermission = false
        clearInstallSession()
        val first = when {
            backup -> InstallRoute.SESSION
            lastRoute == InstallRoute.VIEW -> InstallRoute.INSTALL_PACKAGE
            else -> InstallRoute.VIEW
        }
        for (route in installRoutes(first, installPermissionConfirmed)) {
            when (route) {
                InstallRoute.VIEW, InstallRoute.INSTALL_PACKAGE -> {
                    if (!ApkInstaller.launch(context, apk, route)) continue
                    lastRoute = route
                    installHint = "请在系统安装页确认。若未弹出，可重试以切换安装入口"
                    return
                }
                InstallRoute.SETTINGS -> {
                    openInstallSettings(context)
                    return
                }
                InstallRoute.SESSION -> lastRoute = route
            }
        }

        preparingInstall = true
        installHint = "正在准备安装包…"
        viewModelScope.launch {
            try {
                val id = withContext(Dispatchers.IO) { ApkInstaller.prepare(app, apk) }
                installSession = id
                if (!showUpdateDialog || updateState != ready) {
                    clearInstallSession()
                    return@launch
                }
                ApkInstaller.commit(app, id)
                installHint = "正在等待系统确认…"
            } catch (e: Exception) {
                clearInstallSession()
                installHint = "备用安装启动失败，请检查可用空间或保存安装包手动安装"
            } finally {
                preparingInstall = false
            }
        }
    }

    private fun clearInstallSession() {
        installSession?.let { ApkInstaller.abandon(app, it) }
        installSession = null
    }

    fun onInstallStatus(context: Context, result: Intent) {
        val id = result.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id != installSession) return
        val status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = IntentCompat.getParcelableExtra(result, Intent.EXTRA_INTENT, Intent::class.java)
            if (!showUpdateDialog || confirm == null || runCatching { context.startActivity(confirm) }.isFailure) {
                clearInstallSession()
                installHint = "无法打开确认页，请重试或保存安装包手动安装"
            }
            return
        }
        installSession = null
        installHint = when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                store.downloadedUpdate = null
                updateState = UpdateState.Idle
                showUpdateDialog = false
                null
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> "安装已取消，可重新安装"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "系统阻止了安装，请检查电视的安装限制"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "电视存储空间不足，请清理空间后重试"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "与已安装版本冲突，请确认安装包签名是否一致"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "当前电视系统不兼容此安装包"
            PackageInstaller.STATUS_FAILURE_INVALID -> {
                store.downloadedUpdate = null
                (updateState as? UpdateState.Ready)?.let { updateState = UpdateState.Available(it.info) }
                "系统判定安装包无效，请重新下载"
            }
            else -> "系统安装失败，请重试或保存安装包手动安装"
        }
        val detail = result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        if (installHint != null && !detail.isNullOrBlank()) installHint += "（${detail.take(100)}）"
    }

    fun saveUpdate(destination: Uri? = null) {
        val ready = updateState as? UpdateState.Ready ?: return
        if (preparingInstall) return
        preparingInstall = true
        installHint = "正在保存安装包…"
        viewModelScope.launch {
            installHint = runCatching {
                withContext(Dispatchers.IO) {
                    ApkInstaller.verify(app, ready.file, ready.info)
                    ApkInstaller.saveCopy(app, ready.file, destination)
                }
                if (destination == null) "已保存到「下载」目录，可用文件管理器安装" else "已保存，可用文件管理器安装"
            }.getOrElse { "保存失败：${it.message ?: "请检查存储空间"}" }
            preparingInstall = false
        }
    }

    fun onAppResume(context: Context) {
        if (updateState !is UpdateState.Ready) return
        installPermissionConfirmed = ApkInstaller.canRequestInstall(app)
        if (!awaitingPermission) {
            if (lastRoute != null && showUpdateDialog && installSession == null) {
                installHint = "安装尚未完成，可重试切换入口，或保存安装包手动安装"
            }
            return
        }
        awaitingPermission = false
        if (installPermissionConfirmed) installUpdate(context)
        else installHint = "如果已授权，请选「立即安装」打开系统安装器"
    }

    // ------------------------------------------------------------ 提示

    var toast by mutableStateOf<String?>(null)
        private set

    fun showToast(message: String) {
        toast = message
    }

    fun consumeToast() {
        toast = null
    }

    /** 供只读场景使用 */
    fun updateInfoOrNull(): UpdateInfo? = when (val state = updateState) {
        is UpdateState.Available -> state.info
        is UpdateState.Downloading -> state.info
        is UpdateState.Ready -> state.info
        is UpdateState.Failed -> state.info
        else -> null
    }
}
