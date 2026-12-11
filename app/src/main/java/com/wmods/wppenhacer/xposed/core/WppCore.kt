package com.wmods.wppenhacer.xposed.core

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.graphics.drawable.Drawable
import android.os.Environment
import android.text.TextUtils
import android.util.LruCache
import android.widget.Toast
import androidx.core.content.edit
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.highcapable.yukihookapi.hook.param.PackageParam
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.views.dialog.BottomDialogWpp
import com.wmods.wppenhacer.xposed.bridge.WaeIIFace
import com.wmods.wppenhacer.xposed.bridge.client.BaseClient
import com.wmods.wppenhacer.xposed.bridge.client.BridgeClientKt
import com.wmods.wppenhacer.xposed.bridge.client.ProviderClientKt
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.core.devkit.UnobfuscatorCache
import com.wmods.wppenhacer.xposed.utils.CDSharedPreferences
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.YukiLog
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.luckypray.dexkit.query.enums.StringMatchType
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("StaticFieldLeak")
@Suppress("UNUSED")
object WppCore {
    @JvmStatic
    val listenerActivity: ConcurrentHashMap.KeySetView<ActivityChangeState, Boolean> =
        ConcurrentHashMap.newKeySet<ActivityChangeState>()

    @JvmField
    internal var mCurrentActivity: Activity? = null

    private val DEVICE_SUFFIX_REGEX = Regex("\\.[\\d:]+@")
    private var mGenJidMethod: Method? = null
    private var bottomDialog: Class<*>? = null
    private var _privPrefs: SharedPreferences? = null
    private var mStartUpConfig: Any? = null
    private var mActionUser: Any? = null

    @Volatile
    private var mWaDatabase: SQLiteDatabase? = null
    private val contactNameCache = LruCache<String, String>(200)

    @JvmField
    var client: BaseClient? = null

    private var mCachedMessageStore: Any? = null
    private var convertLidToJid: Method? = null
    private var mWaJidMapRepository: Any? = null
    private var convertJidToLid: Method? = null
    private var actionUser: Class<*>? = null

    /**
     * Recent WhatsApp builds moved plain text sending off the ActionUser
     * class, which is why the old lookup finds nothing there.
     */
    private var textSenderClass: Class<*>? = null
    private var mTextSender: Any? = null
    private var cachedMessageStoreKey: Method? = null
    private var conversationJidField: Field? = null
    private var meManagerPhoneJidField: Field? = null
    private var meManagerInstance: Any? = null
    private var meManagerPhoneJidGetters: List<Method> = emptyList()
    private var mConversationDelegate: Any? = null
    private var statusToMessageMethod: Method? = null
    private var statusToMessageMapper: Any? = null
    private var currentConversationJid: FMessageWpp.UserJid? = null
    private val conversationJids = WeakHashMap<Activity, FMessageWpp.UserJid>()


    @JvmStatic
    @Throws(Exception::class)
    fun initialize(packageParam: PackageParam, loader: ClassLoader, pref: SharedPreferences) {
        packageParam.apply {
            _privPrefs = Utils.application.getSharedPreferences("WaGlobal", Context.MODE_PRIVATE)

            // init UserJID
            val companionField = FMessageWpp.UserJid.TYPE_JID.getDeclaredField("Companion")
            mGenJidMethod = ReflectionUtils.findMethodUsingFilter(companionField.type) { m ->
                m.parameterCount == 1 && String::class.java == m.parameterTypes[0] && FMessageWpp.UserJid.TYPE_JID == m.returnType
            }

            // Bottom Dialog
            bottomDialog = Unobfuscator.loadDialogViewClass(loader)

            conversationJidField = Unobfuscator.loadUserJidConversationDelegate(loader)
            conversationJidField!!.declaringClass.resolve().constructor { }.hookAll {
                after {
                    mConversationDelegate = instance
                }
            }

            // StartUpPrefs
            val startPrefsConfig = Unobfuscator.loadStartPrefsConfig(loader)
            startPrefsConfig.hook {
                before {
                    mStartUpConfig = instance
                }
            }

            // ActionUser
            actionUser = Unobfuscator.loadActionUser(loader)
            YukiLog.log("ActionUser: ${actionUser?.name}")
            actionUser!!.resolve().constructor { }.hookAll {
                after {
                    mActionUser = instance
                }
            }

            // Text sender, captured the same way as ActionUser above.
            textSenderClass = runCatching { loader.loadClass(TEXT_SENDER_CLASS) }.getOrNull()
            YukiLog.log("TextSender: ${textSenderClass?.name ?: "not found"}")
            textSenderClass?.let { sender ->
                sender.resolve().constructor { }.hookAll {
                    after { mTextSender = instance }
                }
            }

            // CachedMessageStore
            cachedMessageStoreKey = Unobfuscator.loadCachedMessageStoreKey(loader)
            cachedMessageStoreKey!!.declaringClass.resolve().constructor { }.hookAll {
                after {
                    mCachedMessageStore = instance
                }
            }

            // WaJidMap
            convertLidToJid = Unobfuscator.loadConvertLidToJid(loader)
            convertJidToLid = Unobfuscator.loadConvertJidToLid(loader)
            convertLidToJid!!.declaringClass.resolve().constructor { }.hookAll {
                after {
                    mWaJidMapRepository = instance
                }
            }

            // load me current PhoneJid
            val meManagerClass = Unobfuscator.loadMeManagerClass(loader)
            val phoneJidType = FMessageWpp.UserJid.TYPE_PHONEUSERJID
            meManagerPhoneJidField = ReflectionUtils.getFieldByType(meManagerClass, phoneJidType)
            meManagerPhoneJidGetters = meManagerClass.declaredMethods
                .filter {
                    it.parameterCount == 0 &&
                            it.returnType == phoneJidType &&
                            Modifier.isPublic(it.modifiers) &&
                            !Modifier.isStatic(it.modifiers)
                }
                .onEach { it.isAccessible = true }
            meManagerClass.resolve().constructor { }.hookAll {
                before {
                    meManagerInstance = instance
                }
            }

            // Load wa database
            loadWADatabase()
            hookStatusToMessageMapper(loader)
            hookConversationUserJid(loader)
            initBridge(Utils.application)
        }
    }

    private fun PackageParam.hookConversationUserJid(loader: ClassLoader) {
        val conversationClass =
            Unobfuscator.findFirstClassUsingName(loader, StringMatchType.EndsWith, ".Conversation")

        Activity::class.java.resolve().method {
            name = "onCreate"
        }.hookAll {
            before {
                if (conversationClass.isInstance(instance)) {
                    val activity = instance as Activity
                    val jid = activity.intent.extras?.getString("jid")
                    if (jid != null) {
                        val userJid = FMessageWpp.UserJid(jid)
                        conversationJids[activity] = userJid
                        currentConversationJid = userJid
                    }
                }
            }
        }

        Activity::class.java.resolve().method {
            name = "onResume"
            emptyParameters()
        }.hookAll {
            before {
                if (conversationClass.isInstance(instance)) {
                    conversationJids[instance as Activity]?.let { currentConversationJid = it }
                }
            }
        }

        Activity::class.java.resolve().method {
            name = "onDestroy"
        }.hookAll {
            before {
                if (conversationClass.isInstance(instance)) {
                    val jid = conversationJids.remove(instance as Activity)
                    if (jid == currentConversationJid || conversationJids.isEmpty()) {
                        currentConversationJid = null
                    }
                }
            }
        }

    }

    private fun PackageParam.hookStatusToMessageMapper(loader: ClassLoader) {
        statusToMessageMethod = Unobfuscator.loadFStatusToFMessage(loader)
        statusToMessageMethod!!.declaringClass.resolve().constructor { }.hookAll {
            after {
                statusToMessageMapper = instance
            }
        }
    }

    @JvmStatic
    fun getPhoneJidFromUserJid(lid: Any?): Any? {
        if (lid == null) return null
        try {
            var rawString = ReflectionUtils.callMethod(lid, "getRawString") as? String
            if (rawString == null || !rawString.contains("@lid")) return lid
            rawString = rawString.replaceFirst(DEVICE_SUFFIX_REGEX, "@")
            val newUser = createUserJid(rawString)
            val result = ReflectionUtils.callMethod(convertLidToJid, mWaJidMapRepository, newUser)
            return result ?: lid
        } catch (e: Exception) {
            YukiLog.log(e)
        }
        return lid
    }

    @JvmStatic
    fun getUserJidFromPhoneJid(userJid: Any?): Any? {
        if (userJid == null) return null
        try {
            var rawString = ReflectionUtils.callMethod(userJid, "getRawString") as? String
            if (rawString == null || rawString.contains("@lid")) return userJid
            rawString = rawString.replaceFirst(DEVICE_SUFFIX_REGEX, "@")
            val newUser = createUserJid(rawString)
            val result = ReflectionUtils.callMethod(convertJidToLid, mWaJidMapRepository, newUser)
            return result ?: userJid
        } catch (e: Exception) {
            YukiLog.log(e)
        }
        return userJid
    }

    fun initBridge(context: Context) {
        val cache = UnobfuscatorCache.getInstance()
        val preferredOrder = cache.getHookInt("preferredOrder", 1)

        val primaryClient =
            if (preferredOrder == 0) ProviderClientKt() else BridgeClientKt(context)
        val fallbackClient =
            if (preferredOrder == 0) BridgeClientKt(context) else ProviderClientKt()

        if (tryConnectBridge(primaryClient)) return

        if (tryConnectBridge(fallbackClient)) {
            val newPreferredOrder = if (preferredOrder == 0) 1 else 0
            cache.putHookInt("preferredOrder", newPreferredOrder)
            return
        }
        YukiLog.log("Bridge not connected, continuing without it")
    }

    @JvmStatic
    @Throws(Exception::class)
    private fun tryConnectBridge(baseClient: BaseClient): Boolean {
        return try {
            YukiLog.log("Trying to connect to ${baseClient.javaClass.simpleName}")
            client = baseClient
            runBlocking {
                val canLoad = baseClient.connect()
                if (!canLoad) throw Exception()
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    @JvmStatic
    fun sendMessage(number: String, message: String) {
        sendMessageToRawJid("$number@s.whatsapp.net", message)
    }

    /**
     * Sends a text message to any raw JID, so group chats ("<id>@g.us") work as
     * well as individual contacts ("<number>@s.whatsapp.net").
     *
     * [sendMessage] delegates here, so its behaviour is unchanged.
     */
    /**
     * Sends through the class that now owns plain text sending.
     *
     * Looks for its two-argument "chat plus text" method rather than a fixed
     * name, and only calls it once the chat argument is known to accept the
     * JID, so a mismatch is reported instead of guessed at.
     *
     * @return true when the message was handed to WhatsApp.
     */
    private fun trySendViaTextSender(rawJid: String, message: String): Boolean {
        val cls = textSenderClass ?: return false
        val instance = mTextSender ?: run {
            YukiLog.log("textsender: no instance captured yet")
            return false
        }
        val jid = createUserJid(rawJid) ?: run {
            YukiLog.log("textsender: could not build a JID for $rawJid")
            return false
        }
        val candidates = cls.declaredMethods.filter { m ->
            m.returnType == Void.TYPE && m.parameterCount == 2 &&
                    m.parameterTypes[1] == String::class.java
        }
        for (m in candidates) {
            val chatType = m.parameterTypes[0]
            val accepts = chatType.isInstance(jid)
            YukiLog.log(
                "textsender: ${m.name} wants ${chatType.name}, " +
                        "jid is ${jid.javaClass.name}, accepts=$accepts"
            )
            if (!accepts) {
                var t: Class<*>? = chatType
                while (t != null && t != Any::class.java) {
                    YukiLog.log("textsender:   ${m.name} arg type chain: ${t.name}")
                    t = t.superclass
                }
                continue
            }
            return try {
                m.isAccessible = true
                m.invoke(instance, jid, message)
                YukiLog.log("textsender: sent to $rawJid via ${m.name}")
                true
            } catch (e: Throwable) {
                YukiLog.log("textsender: ${m.name} threw $e")
                false
            }
        }
        YukiLog.log("textsender: no usable method (2-arg candidates=${candidates.size})")
        return false
    }

    @JvmStatic
    fun sendMessageToRawJid(rawJid: String, message: String) {
        if (trySendViaTextSender(rawJid, message)) {
            Utils.showToast("Message sent to $rawJid", Toast.LENGTH_SHORT)
            return
        }
        try {
            val senderMethod = ReflectionUtils.findMethodUsingFilterIfExists(actionUser) { method ->
                List::class.java.isAssignableFrom(method.returnType) &&
                        ReflectionUtils.findIndexOfType(
                            method.parameterTypes,
                            String::class.java
                        ) != -1
            }
            if (senderMethod == null) {
                // Previously this fell through silently, which made a failed send
                // indistinguishable from a successful one. Log the candidates so
                // the filter can be corrected against a new WhatsApp build.
                YukiLog.log("sendMessageToRawJid: no sender method on ${actionUser?.name}")
                actionUser?.declaredMethods?.forEach { m ->
                    YukiLog.log(
                        "  candidate: ${m.returnType.simpleName} ${m.name}(" +
                            m.parameterTypes.joinToString { it.simpleName } + ")"
                    )
                }
                Utils.showToast("Sender method not found", Toast.LENGTH_SHORT)
                return
            }
            YukiLog.log(
                "sendMessageToRawJid: jid=$rawJid via ${senderMethod.name}(" +
                    senderMethod.parameterTypes.joinToString { it.simpleName } + ")"
            )
            run {
                val userJid = createUserJid(rawJid)
                if (userJid == null) {
                    YukiLog.log("sendMessageToRawJid: createUserJid returned null for $rawJid")
                    Utils.showToast("UserJID not found", Toast.LENGTH_SHORT)
                    return
                }
                YukiLog.log("sendMessageToRawJid: jid class=${userJid.javaClass.name}")
                val instance = getActionUser()
                if (instance == null) {
                    YukiLog.log("sendMessageToRawJid: ActionUser instance is null")
                    Utils.showToast("ActionUser not ready", Toast.LENGTH_SHORT)
                    return
                }
                val newObject = arrayOfNulls<Any>(senderMethod.parameterCount)
                for (i in newObject.indices) {
                    val param = senderMethod.parameterTypes[i]
                    newObject[i] = ReflectionUtils.getDefaultValue(param)
                }
                val index =
                    ReflectionUtils.findIndexOfType(senderMethod.parameterTypes, String::class.java)
                newObject[index] = message
                val index2 =
                    ReflectionUtils.findIndexOfType(senderMethod.parameterTypes, List::class.java)
                newObject[index2] = Collections.singletonList(userJid)
                YukiLog.log("sendMessageToRawJid: invoking with ${newObject.size} args")
                val result = senderMethod.invoke(instance, *newObject)
                YukiLog.log("sendMessageToRawJid: invoke returned ${result ?: "null"}")
                Utils.showToast("Message sent to $rawJid", Toast.LENGTH_SHORT)
            }
        } catch (e: Exception) {
            Utils.showToast("Error in sending message:${e.message}", Toast.LENGTH_SHORT)
            YukiLog.log(e)
        }
    }

    /**
     * Classes the first sweep flagged as plausible homes for the text sender:
     * those with a (List, String) -> List method, those whose methods take an
     * FMessage alongside a String and recipient lists, and those holding the
     * strings WhatsApp logs while sending.
     */
    /**
     * The class that owns text sending on this WhatsApp build. Obfuscated
     * names move between releases, so a failure to find it is reported rather
     * than left to surface as a message that never arrives.
     */
    private const val TEXT_SENDER_CLASS = "X.6ZW"

    private val SENDER_SUSPECTS = listOf(
        "X.6ZW", "X.0bk", "X.13n", "X.19f", "X.7ql", "X.FI8", "X.1oC"
    )

    /**
     * Reports everything needed to locate WhatsApp's current text-send entry
     * point: the class the sender lookup runs against, with its whole
     * hierarchy, and an app-wide search for plausible replacements.
     *
     * Runs only when a debug broadcast asks for it, so it costs nothing
     * during normal use.
     */
    @JvmStatic
    fun dumpSenderCandidates() {
        Utils.databaseExecutor.execute {
            try {
                YukiLog.log("SENDERDUMP: begin on ${actionUser?.name}")
                var cls: Class<*>? = actionUser
                while (cls != null && cls != Any::class.java) {
                    val c = cls
                    YukiLog.log("SENDERDUMP: class ${c.name}")
                    c.declaredMethods.forEach { m ->
                        YukiLog.log(
                            "SENDERDUMP:   ${m.returnType.name} ${m.name}(" +
                                    m.parameterTypes.joinToString { it.name } + ")"
                        )
                    }
                    cls = c.superclass
                }

                // The classes the first sweep pointed at, in full. Plain
                // reflection, so the whole shape including modifiers is visible.
                val ldr = actionUser?.classLoader
                if (ldr != null) {
                    for (name in SENDER_SUSPECTS) {
                        val target = runCatching { ldr.loadClass(name) }.getOrNull()
                        if (target == null) {
                            YukiLog.log("SENDERDUMP: $name not loadable")
                            continue
                        }
                        var c: Class<*>? = target
                        while (c != null && c != Any::class.java) {
                            YukiLog.log("SENDERDUMP: === ${c.name} ===")
                            c.declaredMethods.forEach { m ->
                                YukiLog.log(
                                    "SENDERDUMP:   ${Modifier.toString(m.modifiers)} " +
                                            "${m.returnType.name} ${m.name}(" +
                                            m.parameterTypes.joinToString { it.name } + ")"
                                )
                            }
                            c = c.superclass
                        }
                    }
                }

                // What the code that logs about sending actually calls.
                Unobfuscator.withDexKitBridge { bridge ->
                    for (p in listOf("sendTextMessage", "MessageSender")) {
                        val hits = bridge.findMethod {
                            matcher { addUsingString(p, StringMatchType.Contains) }
                        }
                        for (md in hits) {
                            YukiLog.log(
                                "SENDERDUMP: '$p' in ${md.className}->${md.name}(" +
                                        md.paramTypeNames.joinToString() + "): " +
                                        md.returnTypeName
                            )
                            md.invokes.take(25).forEach { inv ->
                                YukiLog.log(
                                    "SENDERDUMP:     calls ${inv.className}->${inv.name}(" +
                                            inv.paramTypeNames.joinToString() + "): " +
                                            inv.returnTypeName
                                )
                            }
                        }
                    }
                    0
                }
                YukiLog.log("SENDERDUMP: end")
            } catch (e: Throwable) {
                YukiLog.log("SENDERDUMP: failed: $e")
            }
        }
    }

    @JvmStatic
    fun sendReaction(s: String, objMessage: Any?) {
        try {
            val senderMethod = ReflectionUtils.findMethodUsingFilter(actionUser) { method ->
                method.parameterCount == 3 && method.parameterTypes.contentEquals(
                    arrayOf(
                        FMessageWpp.TYPE,
                        String::class.java,
                        Boolean::class.javaPrimitiveType
                    )
                )
            }
            senderMethod.invoke(getActionUser(), objMessage, s, !TextUtils.isEmpty(s))
        } catch (e: Exception) {
            Utils.showToast("Error in sending reaction:${e.message}", Toast.LENGTH_SHORT)
            YukiLog.log(e)
        }
    }

    @JvmStatic
    fun getActionUser(): Any? {
        try {
            if (mActionUser == null) {
                mActionUser = actionUser?.constructors?.get(0)?.newInstance()
            }
        } catch (e: Exception) {
            YukiLog.log(e)
        }
        return mActionUser
    }

    @JvmStatic
    @Synchronized
    fun loadWADatabase() {
        if (mWaDatabase != null) return
        val dataDir = Utils.application.filesDir.parentFile
        val database = File(dataDir, "databases/wa.db")
        if (database.exists()) {
            mWaDatabase = SQLiteDatabase.openDatabase(
                database.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY
            )
        }
    }

    @JvmStatic
    fun getCurrentActivity(): Activity? {
        return mCurrentActivity
    }

    val homeActivityClass: Class<*> by lazy {
        Unobfuscator.findFirstClassUsingName(
            Utils.appClassLoader,
            StringMatchType.EndsWith,
            ".HomeActivity"
        )
    }

    val tabsPagerClass: Class<*> by lazy {
        Unobfuscator.findFirstClassUsingName(
            Utils.appClassLoader,
            StringMatchType.EndsWith,
            ".TabsPager"
        )
    }

    val viewOnceViewerActivityClass: Class<*> by lazy {
        Unobfuscator.findFirstClassUsingName(
            Utils.appClassLoader,
            StringMatchType.EndsWith,
            ".ViewOnceViewerActivity"
        )
    }

    val aboutActivityClass: Class<*> by lazy {
        Unobfuscator.findFirstClassUsingName(
            Utils.appClassLoader,
            StringMatchType.EndsWith,
            ".About"
        )
    }

    val dataUsageActivityClass: Class<*> by lazy {
        Unobfuscator.findFirstClassUsingName(
            Utils.appClassLoader,
            StringMatchType.EndsWith,
            ".SettingsDataUsageActivity"
        )
    }

    val voipManagerClass: Class<*> by lazy {
        Unobfuscator.findFirstClassUsingName(
            Utils.appClassLoader,
            StringMatchType.EndsWith,
            ".Voip"
        )
    }

    val voipCallInfoClass: Class<*> by lazy {
        Unobfuscator.findFirstClassUsingName(
            Utils.appClassLoader,
            StringMatchType.EndsWith,
            ".CallInfo"
        )
    }

    @JvmStatic
    fun getDefaultTheme(): Int {
        if (mStartUpConfig != null) {
            val result =
                ReflectionUtils.findMethodUsingFilterIfExists(mStartUpConfig!!.javaClass) { method ->
                    method.parameterCount == 0 && method.returnType == Int::class.javaPrimitiveType
                }
            if (result != null) {
                val value = ReflectionUtils.callMethod(result, mStartUpConfig)
                if (value != null) return value as Int
            }
        }
        val dataDir = Utils.getAccountDataDir()
        val startupPrefs = CDSharedPreferences(File(dataDir, "shared_prefs/startup_prefs.xml"))
        return startupPrefs.getInt("night_mode", 0)
    }

    @JvmStatic
    fun getContactName(userJid: FMessageWpp.UserJid): String {
        loadWADatabase()
        if (mWaDatabase == null || userJid.isNull) return "Whatsapp Contact"
        val rawJid = userJid.phoneRawString ?: return "Whatsapp Contact"
        contactNameCache.get(rawJid)?.let { return it }

        val name = getSContactName(userJid, false)
        val result = if (!TextUtils.isEmpty(name)) name else getWppContactName(userJid)
        contactNameCache.put(rawJid, result)
        return result
    }

    @JvmStatic
    fun getSContactName(userJid: FMessageWpp.UserJid?, saveOnly: Boolean): String {
        loadWADatabase()
        if (mWaDatabase == null || userJid == null) return ""
        val selection = if (saveOnly) "jid = ? AND raw_contact_id > 0" else "jid = ?"
        var name: String? = null
        val rawJid = userJid.phoneRawString
        mWaDatabase?.query(
            "wa_contacts", arrayOf("display_name"), selection,
            arrayOf(rawJid), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                name = cursor.getString(0)
            }
        }
        return name ?: ""
    }

    @JvmStatic
    fun getWppContactName(userJid: FMessageWpp.UserJid): String {
        loadWADatabase()
        if (mWaDatabase == null || userJid.isNull) return ""
        var name: String? = null
        val rawJid = userJid.phoneRawString
        mWaDatabase?.query(
            "wa_vnames", arrayOf("verified_name"), "jid = ?",
            arrayOf(rawJid), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                name = cursor.getString(0)
            }
        }
        return name ?: ""
    }

    @JvmStatic
    fun getFMessageFromKey(messageKey: Any?): Any? {
        if (messageKey == null) return null
        return try {
            if (mCachedMessageStore == null) {
                YukiLog.log("CachedMessageStore is null")
                return null
            }
            cachedMessageStoreKey?.invoke(mCachedMessageStore, messageKey)
        } catch (e: Exception) {
            YukiLog.log(e)
            null
        }
    }

    @JvmStatic
    fun getFMessageFromRowId(rowId: Long): Any? {
        val messageStore = mCachedMessageStore ?: return null
        val method = Unobfuscator.loadCachedMessageStoreRowIdMethod(messageStore.javaClass.classLoader!!)
            ?.takeIf { it.declaringClass.isInstance(messageStore) } ?: return null
        return try {
            method.invoke(messageStore, rowId)
        } catch (e: Exception) {
            YukiLog.log(e)
            null
        }
    }

    @JvmStatic
    fun createUserJid(rawjid: String?): Any? {
        if (rawjid == null) return null
        return try {
            mGenJidMethod?.invoke(null, rawjid)
        } catch (e: Exception) {
            YukiLog.log(e)
            null
        }
    }

    @JvmStatic
    fun getCurrentUserJid(): FMessageWpp.UserJid? {
        if (currentConversationJid != null) return currentConversationJid
        return try {
            val conversation = getCurrentConversation() ?: return null
            var conversationDelegate = mConversationDelegate
            if (conversation.javaClass.simpleName == "HomeActivity") {
                val convFragmentMethod =
                    Unobfuscator.loadHomeConversationFragmentMethod(conversation.classLoader)
                val convFragment = if (Modifier.isStatic(convFragmentMethod.modifiers)) {
                    convFragmentMethod.invoke(null, conversation)
                } else {
                    convFragmentMethod.invoke(conversation)
                }
                conversationDelegate =
                    Unobfuscator.loadHomeConversationDelegateFields(conversation.classLoader)
                        .fold(convFragment) { holder, field ->
                            holder?.let { field.apply { isAccessible = true }.get(it) }
                        }
            }
            FMessageWpp.UserJid(conversationJidField?.get(conversationDelegate))
        } catch (_: Exception) {
            FMessageWpp.UserJid()
        }
    }

    @JvmStatic
    fun stripJID(str: String?): String? {
        try {
            if (str == null) return null
            if (str.contains(".") && str.contains("@") && str.indexOf(".") < str.indexOf("@")) {
                return str.substring(0, str.indexOf("."))
            } else if (str.contains("@g.us") || str.contains("@s.whatsapp.net") || str.contains("@broadcast")
                || str.contains("@lid")
            ) {
                return str.substring(0, str.indexOf("@"))
            }
            return str
        } catch (e: Exception) {
            YukiLog.log(e)
            return str
        }
    }


    @JvmStatic
    fun getMyName(): String {
        val dataDir = Utils.getAccountDataDir()
        val startupPrefs = CDSharedPreferences(File(dataDir, "shared_prefs/startup_prefs.xml"))
        return startupPrefs.getString("push_name", "WhatsApp") ?: "WhatsApp"
    }

    @JvmStatic
    fun getMainPrefs(): SharedPreferences {
        val dataDir = Utils.getAccountDataDir()
        return CDSharedPreferences(
            File(
                dataDir,
                "shared_prefs/${Utils.application.packageName}_preferences_light.xml"
            )
        )
    }

    @JvmStatic
    fun getMyBio(): String {
        val mainPrefs = getMainPrefs()
        val currentStatus = mainPrefs.getString("my_current_status", "").orEmpty()
        if (currentStatus.trim().isEmpty()) {
            return mainPrefs.getString("my_current_evolved_about_text", "").orEmpty()
        }
        return currentStatus
    }

    @JvmStatic
    fun getMyPhoto(): Drawable? {
        val dataDir = Utils.getAccountDataDir()
        val file = File(dataDir, "files/me.jpg")
        if (file.exists()) return Drawable.createFromPath(file.absolutePath)
        return null
    }

    @JvmStatic
    fun createBottomDialog(context: Context): BottomDialogWpp {
        return BottomDialogWpp(ReflectionUtils.newInstance(bottomDialog!!, context, 0) as Dialog)
    }

    @JvmStatic
    fun getCurrentConversation(): Activity? {
        if (mCurrentActivity == null) return null
        try {
            val conversation =
                ReflectionUtils.findClass(
                    "com.whatsapp.Conversation",
                    mCurrentActivity!!.classLoader
                )
            if (conversation.isInstance(mCurrentActivity)) return mCurrentActivity

            if (mCurrentActivity!!.resources.configuration.smallestScreenWidthDp >= 600 && homeActivityClass.isInstance(
                    mCurrentActivity
                )
            ) {
                return mCurrentActivity
            }
        } catch (_: Exception) {
        }
        return null
    }

    @SuppressLint("DiscouragedPrivateApi")
    @JvmStatic
    fun getCurrentChatTitle(): String? {
        try {
            val conversation = getCurrentConversation() ?: return null

            try {
                val f = Activity::class.java.getDeclaredField("mTitle")
                f.isAccessible = true
                val titleObj = f.get(conversation)
                if (titleObj is CharSequence) {
                    val title = titleObj.toString()
                    if (!TextUtils.isEmpty(title) && !title.equals("WhatsApp", ignoreCase = true)) {
                        return title
                    }
                }
            } catch (_: Throwable) {
            }

            val activityTitle = conversation.title
            if (!activityTitle.isNullOrEmpty() && !activityTitle.toString()
                    .equals("WhatsApp", ignoreCase = true)
            ) {
                return activityTitle.toString()
            }
        } catch (_: Throwable) {
        }
        return null
    }

    @JvmStatic
    fun getPrivPrefs(): SharedPreferences {
        if (_privPrefs == null) {
            _privPrefs = Utils.application.getSharedPreferences("WaGlobal", Context.MODE_PRIVATE)
        }
        return _privPrefs!!
    }

    @JvmStatic
    fun setPrivString(key: String, value: String?) {
        getPrivPrefs().edit(commit = true) { putString(key, value) }
    }

    @JvmStatic
    fun getPrivString(key: String, defaultValue: String?): String? {
        return getPrivPrefs().getString(key, defaultValue)
    }

    @JvmStatic
    fun getPrivJSON(key: String, defaultValue: JSONObject): JSONObject {
        val jsonStr = getPrivPrefs().getString(key, null) ?: return defaultValue
        return try {
            JSONObject(jsonStr)
        } catch (_: Exception) {
            defaultValue
        }
    }

    @JvmStatic
    fun setPrivJSON(key: String, value: JSONObject) {
        getPrivPrefs().edit(commit = true) { putString(key, value.toString()) }
    }

    @SuppressLint("ApplySharedPref")
    @JvmStatic
    fun removePrivKey(s: String?) {
        val prefs = getPrivPrefs()
        if (s != null && prefs.contains(s)) {
            prefs.edit(commit = true) { remove(s) }
        }
    }

    @SuppressLint("ApplySharedPref")
    @JvmStatic
    fun setPrivBoolean(key: String, value: Boolean) {
        getPrivPrefs().edit(commit = true) { putBoolean(key, value) }
    }

    @JvmStatic
    fun getPrivBoolean(key: String, defaultValue: Boolean): Boolean {
        return getPrivPrefs().getBoolean(key, defaultValue)
    }

    @JvmStatic
    fun addListenerActivity(listener: ActivityChangeState) {
        listenerActivity.add(listener)
    }

    @JvmStatic
    @Throws(Exception::class)
    fun getClientBridge(): WaeIIFace? {
        if (!isBridgeConnected()) {
            synchronized(WppCore::class.java) {
                if (!isBridgeConnected()) {
                    if (client == null) {
                        throw Exception("Bridge client not initialized")
                    }
                    client?.tryReconnect()
                    if (!isBridgeConnected()) {
                        throw Exception("Failed connect to Bridge")
                    }
                }
            }
        }
        return client?.service
    }

    @JvmStatic
    private fun isBridgeConnected(): Boolean {
        val currentClient = client ?: return false
        val service = currentClient.service
        return service != null && service.asBinder().isBinderAlive && service.asBinder()
            .pingBinder()
    }

    @JvmStatic
    fun getMyUserJid(): FMessageWpp.UserJid? {
        return try {
            val meManager = meManagerInstance ?: return null
            val phoneJid = meManagerPhoneJidGetters.firstNotNullOfOrNull { getter ->
                runCatching { getter.invoke(meManager) }.getOrNull()
            } ?: meManagerPhoneJidField?.get(meManager)
            FMessageWpp.UserJid(phoneJid)
        } catch (e: Exception) {
            YukiLog.log(e)
            null
        }
    }

    @JvmStatic
    fun getRootWhatsAppDir(): File {
        val mediaDirs = Utils.application.externalMediaDirs
        val appName =
            Utils.application.packageManager.getApplicationLabel(Utils.application.applicationInfo)
        if (mediaDirs.isNotEmpty()) {
            val rootDir = File(mediaDirs[0], appName.toString())
            if (rootDir.exists()) return rootDir
        }
        return File(Environment.getExternalStorageDirectory(), appName.toString())
    }

    @JvmStatic
    fun getFMessageFromFStatus(status: Any?): Any? {
        if (status == null) return null

        return try {
            ensureStatusToMessageMapperCreated()
            val mapper = statusToMessageMapper
            val mapperMethod = statusToMessageMethod
            if (mapper == null || mapperMethod == null) {
                YukiLog.log("mMapFStatusToFMessage is null")
                return null
            }
            mapperMethod.invoke(mapper, status)
        } catch (exception: Exception) {
            YukiLog.log(exception)
            null
        }
    }

    private fun ensureStatusToMessageMapperCreated() {
        if (statusToMessageMapper == null) {
            statusToMessageMethod?.declaringClass?.getDeclaredConstructor()?.newInstance()
        }
    }

    @JvmStatic
    fun getWaDatabase(): SQLiteDatabase? {
        loadWADatabase()
        return mWaDatabase
    }

    fun interface ActivityChangeState {
        fun onChange(activity: Activity, type: ChangeType)

        enum class ChangeType {
            CREATED, STARTED, ENDED, RESUMED, PAUSED, DESTROYED;
        }
    }
}
