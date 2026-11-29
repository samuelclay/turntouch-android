package com.turntouch.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.*
import java.security.SecureRandom
import java.util.Base64
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Twinkly string lights, controlled through each light's local HTTP API
 * (http://<ip>/xled/v1/...). Ported from the Mac's TTModeTwinkly*.m.
 *
 * Twinkly keeps only one valid token per light, so another app logging in
 * invalidates ours: tokens are never persisted, and a 401 triggers one new
 * login and one retry. Writing a brightness or an effect to a light that is
 * off turns it on, so nothing is written to an off light unless it is being
 * turned on. Turning the dimming filter off ({"mode":"disabled"}) does not
 * turn a light on, so Sleep ends with it and the light comes back at full brightness.
 */

/** [status] is the HTTP status, [code] a Twinkly response code or one of ours (negative). */
class TwinklyException(message: String, val status: Int = 0, val code: Int = 0, val network: Boolean = false): Exception(message)

/** A queued write that a cancelled Sleep fade no longer wants. */
internal class TwinklySkipped: Exception()

private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotEmpty() }
private fun JSONObject.number(key: String): Number? = opt(key) as? Number

/** One HTTP exchange. Network failures throw; HTTP and Twinkly errors are left to [checked]. */
open class TwinklyHttp {
    class Response(val status: Int, val json: JSONObject?) {
        fun checked(): JSONObject {
            if(status !in 200..299) throw TwinklyException("HTTP $status", status=status)
            val code=json?.number("code")?.toInt()
            if(code!=null && code!=1000) throw TwinklyException("Twinkly code $code", code=code)
            return json ?: JSONObject()
        }
    }
    open fun exchange(address: String, path: String, method: String="GET", body: JSONObject?=null, token: String?=null, timeoutMillis: Int=8000): Response {
        val connection=try { URL("http://$address/xled/v1/$path").openConnection() as HttpURLConnection }
            catch(e: MalformedURLException) { throw TwinklyException("Invalid address", code=-1) }
        connection.connectTimeout=timeoutMillis; connection.readTimeout=timeoutMillis
        connection.requestMethod=method; connection.instanceFollowRedirects=false; connection.useCaches=false
        token?.let { connection.setRequestProperty("X-Auth-Token",it) }
        try {
            if(body!=null) {
                connection.doOutput=true
                connection.setRequestProperty("Content-Type","application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val status=connection.responseCode
            val text=(if(status in 200..299)connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return Response(status,runCatching { JSONObject(text) }.getOrNull())
        } catch(e: IOException) {
            throw TwinklyException(e.message ?: "Network error",network=true)
        } finally { connection.disconnect() }
    }
}

/**
 * Effect ids: "movie:<unique_id>" (a movie saved on the light, or "movie-id:<id>" without a
 * unique id), "movie" (old firmware's single movie), "effect:<index>" (a built-in effect),
 * or "playlist". Built-in effects have no names and are labeled when displayed.
 */
data class TwinklyEffect(val id: String, val name: String, val movieId: Int?=null) {
    val kind get()=when { id.startsWith("effect:")->"effect"; id=="playlist"->"playlist"; else->"movie" }
    val index get()=id.removePrefix("effect:").toIntOrNull() ?: 0
    val displayName: String get()=when {
        kind=="effect" -> tr("Built-in effect {0}", index+1)
        id=="playlist" && name.isEmpty() -> tr("Playlist")
        name.isNotEmpty() -> name
        else -> tr("Saved effect")
    }
    fun json(): JSONObject=JSONObject().put("id",id).put("name",name).apply { movieId?.let { put("movieId",it) } }
    companion object {
        private val order=listOf("movie","playlist","effect")
        fun from(json: JSONObject?): TwinklyEffect? {
            val id=json?.text("id") ?: return null
            val name=json.opt("name") as? String ?: return null
            return TwinklyEffect(id,name,json.number("movieId")?.toInt())
        }
        /** Movies by name, then the playlist, then built-in effects by index. */
        fun sorted(effects: List<TwinklyEffect>)=effects.sortedWith { a,b ->
            val kind=order.indexOf(a.kind).compareTo(order.indexOf(b.kind))
            when {
                kind!=0 -> kind
                a.kind=="effect" -> a.index.compareTo(b.index)
                else -> String.CASE_INSENSITIVE_ORDER.compare(a.name,b.name)
            }
        }
    }
}

/** A light described by its unauthenticated gestalt, as found by discovery. */
data class TwinklyFound(val id: String, val ip: String, val name: String, val product: String?, val leds: Int) {
    companion object {
        fun from(gestalt: JSONObject?, ip: String): TwinklyFound? {
            // Only answer for a Twinkly: its gestalt carries a hardware id and LED count.
            if(gestalt==null || ip.isEmpty() || !gestalt.has("hw_id") || !gestalt.has("number_of_led")) return null
            val id=gestalt.text("mac")?.lowercase() ?: gestalt.text("uuid") ?: return null
            return TwinklyFound(id,ip,gestalt.text("device_name") ?: gestalt.text("product_name") ?: "Twinkly",
                gestalt.text("product_code"),gestalt.number("number_of_led")?.toInt() ?: 0)
        }
    }
}

class TwinklyLight internal constructor(private val host: Twinkly, val id: String, ip: String) {
    // Saved
    @Volatile var ip=ip; internal set
    @Volatile var name="Twinkly"; internal set
    @Volatile var product: String?=null; internal set
    @Volatile var leds=0; internal set
    @Volatile var lastOnMode: String?=null; private set
    @Volatile var effects: List<TwinklyEffect> = emptyList(); internal set
    /** "twinkly:<uid>" when the light is synced with others in the Twinkly app. */
    @Volatile var groupId: String?=null; internal set
    /** Brightness of an interrupted Sleep, put back by the command that interrupted it, or -1. Never saved. */
    @Volatile var restoreBrightness=-1; private set
    // Live state, refreshed from the light
    @Volatile var ledMode: String?=null; private set
    @Volatile var currentEffectName: String?=null; private set
    /** The playing effect as an effect id ("movie:<unique_id>", "effect:<index>", "playlist"), when known. */
    @Volatile var currentEffectId: String?=null; private set
    @Volatile var brightness=-1; private set
    @Volatile var reachable=false; private set
    /** A request has finished since launch. */
    @Volatile var checked=false; private set
    @Volatile var stateKnown=false; private set
    val isOn get()=ledMode.let { !it.isNullOrEmpty() && it!="off" }
    /** "Twinkly Haight Left" reads as "Haight Left" inside a group name. */
    val shortName get()=if(name.lowercase().startsWith("twinkly ") && name.length>8) name.substring(8) else name
    val fading get()=synchronized(this) { fade!=null }

    // One request at a time per light keeps commands in order, so a fade step can't
    // land after the brightness that an interrupted fade restores. Guards [token].
    private val requestLock=Mutex()
    private var token: String?=null
    // Guarded by this
    private var fade: Job?=null
    private var fadeStart=-1
    private var fadeGeneration=0

    override fun toString()="<Twinkly $name $ip ($id)>"

    fun json(): JSONObject=JSONObject().put("id",id).put("ip",ip).put("name",name).put("leds",leds).apply {
        product?.let { put("product",it) }
        lastOnMode?.let { put("lastOnMode",it) }
        groupId?.let { put("group",it) }
        put("effects",JSONArray(effects.map { it.json() }))
    }

    internal fun restore(json: JSONObject) {
        name=json.text("name") ?: "Twinkly"
        product=json.text("product")
        leds=json.number("leds")?.toInt() ?: 0
        lastOnMode=json.text("lastOnMode")
        groupId=json.text("group")
        val saved=json.optJSONArray("effects") ?: JSONArray()
        effects=(0 until saved.length()).mapNotNull { TwinklyEffect.from(saved.optJSONObject(it)) }
    }

    /** Offline demo only: show a plausible status without talking to anything. */
    internal fun simulate(mode: String, brightness: Int) {
        ledMode=mode; this.brightness=brightness; reachable=true; checked=true; stateKnown=true
        currentEffectName=effects.firstOrNull { it.kind=="movie" }?.displayName
    }

    // HTTP

    internal suspend fun request(path: String, method: String="GET", body: JSONObject?=null, guard: (()->Boolean)?=null): JSONObject {
        val json=try {
            requestLock.withLock {
                if(guard?.invoke()==false) throw TwinklySkipped()
                withContext(Dispatchers.IO) { authorized(path,method,body) }
            }
        } catch(e: TwinklyException) { note(e); throw e }
        note(null)
        return json
    }

    private fun authorized(path: String, method: String, body: JSONObject?): JSONObject {
        val used=token ?: login()
        var response=host.http.exchange(ip,path,method,body,used)
        if(response.status==401) {
            // Another app logged in, which invalidates our token. Log in again once.
            if(token==used) token=null
            response=host.http.exchange(ip,path,method,body,token ?: login())
        }
        return response.checked()
    }

    private fun login(): String {
        val challenge=Base64.getEncoder().encodeToString(ByteArray(32).also { random.nextBytes(it) })
        val json=host.http.exchange(ip,"login","POST",JSONObject().put("challenge",challenge)).checked()
        val newToken=json.text("authentication_token") ?: throw TwinklyException("Login failed",code=-3)
        val response=json.text("challenge-response")
        host.http.exchange(ip,"verify","POST",if(response!=null)JSONObject().put("challenge-response",response) else JSONObject(),newToken).checked()
        token=newToken
        return newToken
    }

    private fun note(error: TwinklyException?) {
        val reachable=error==null || !error.network
        if(reachable!=this.reachable || !checked) {
            checked=true; this.reachable=reachable
            if(!reachable) stateKnown=false
            host.changed()
        }
        if(!reachable) host.unreachable(this)
    }

    // State

    suspend fun refreshState() {
        val mode=try { request("led/mode") } catch(e: TwinklyException) { stateKnown=false; host.changed(); throw e }
        ledMode=mode.text("mode")
        currentEffectName=effectName(mode)
        currentEffectId=effectId(mode)
        var failure: TwinklyException?=null
        try {
            val json=request("led/out/brightness")
            // "disabled" means no dimming filter, so the light runs at full brightness.
            brightness=if(json.opt("mode")=="disabled") FULL else json.number("value")?.toInt() ?: 0
        } catch(e: TwinklyException) { failure=e }
        stateKnown=failure==null
        if(ledMode=="effect") {
            try {
                val json=request("led/effects/current")
                (json.number("preset_id") ?: json.number("effect_id"))?.let {
                    currentEffectId="effect:${it.toInt()}"
                    currentEffectName=TwinklyEffect("effect:${it.toInt()}","").displayName
                }
            } catch(_: TwinklyException) {}
        }
        host.changed()
        failure?.let { throw it }
    }

    private fun effectName(json: JSONObject): String?=when(json.text("mode")) {
        "movie" -> json.text("unique_id")?.let { id -> effects.firstOrNull { it.id=="movie:$id" }?.name } ?: json.text("name")
        "playlist" -> json.text("name") ?: tr("Playlist")
        "color" -> tr("Solid color")
        "effect" -> tr("Built-in effect")
        else -> null
    }

    private fun effectId(json: JSONObject): String?=when(json.text("mode")) {
        "movie" -> json.text("unique_id")?.let { "movie:$it" } ?: json.number("id")?.let { "movie-id:${it.toInt()}" } ?: "movie"
        "playlist" -> "playlist"
        else -> null // Built-in effects are read from led/effects/current.
    }

    /** Reads the light's Twinkly sync group, then its effects. */
    suspend fun fetchDetails() {
        try {
            // Lights synced in the Twinkly app share a group uid; one leads, the rest follow.
            val group=request("summary").optJSONObject("group")
            val uid=group?.text("uid")
            val id=if(uid!=null && group.opt("mode") in listOf("master","slave")) "twinkly:$uid" else null
            if(id!=groupId) { groupId=id; host.store(); host.changed() }
        } catch(e: TwinklyException) { if(e.network) throw e }
        fetchEffects()
    }

    suspend fun fetchEffects() {
        val found=mutableListOf<TwinklyEffect>()
        try {
            request("movies").optJSONArray("movies")?.let { movies ->
                for(i in 0 until movies.length()) {
                    val movie=movies.optJSONObject(i) ?: continue
                    val movieId=movie.number("id")?.toInt() ?: continue
                    val uniqueId=movie.text("unique_id")
                    found+=TwinklyEffect(uniqueId?.let { "movie:$it" } ?: "movie-id:$movieId",movie.text("name") ?: tr("Saved effect {0}", movieId+1),movieId)
                }
            }
        } catch(e: TwinklyException) {
            // Firmware before 2.5.6 has no movie list (404). Any other failure keeps the saved effects.
            if(e.status!=404) throw e
            // That firmware plays its single saved movie in movie mode.
            found+=TwinklyEffect("movie","")
        }
        try {
            val playlist=request("playlist")
            if((playlist.optJSONArray("entries")?.length() ?: 0)>0) found+=TwinklyEffect("playlist",playlist.text("name") ?: "")
        } catch(e: TwinklyException) { if(e.network) throw e }
        val count=try { request("led/effects").number("effects_number")?.toInt() ?: 0 } catch(e: TwinklyException) { if(e.network) throw e; 0 }
        for(index in 0 until count) found+=TwinklyEffect("effect:$index","")
        effects=TwinklyEffect.sorted(found)
        host.store(); host.changed()
    }

    // Commands

    private suspend fun postMode(mode: String, guard: (()->Boolean)?=null) {
        request("led/mode","POST",JSONObject().put("mode",mode),guard)
        ledMode=mode; host.changed()
    }

    private suspend fun postBrightness(value: Int, guard: (()->Boolean)?=null) {
        val clamped=value.coerceIn(0,FULL)
        request("led/out/brightness","POST",JSONObject().put("mode","enabled").put("type","A").put("value",clamped),guard)
        brightness=clamped
    }

    private fun rememberOnMode() {
        // Realtime mode belongs to whichever app is streaming frames, so it is not restored.
        val mode=ledMode ?: return
        if(mode !in listOf("movie","effect","playlist","color","demo") || mode==lastOnMode) return
        lastOnMode=mode; host.store()
    }

    private fun setPendingBrightness(value: Int) { restoreBrightness=value }

    // The brightness of a Sleep interrupted by this command is restored as the light turns on.
    private fun takeBrightnessToRestore(): Int {
        var restore=restoreBrightness
        setPendingBrightness(-1)
        if(restore<0 && stateKnown && brightness==0) restore=FULL
        return restore
    }

    private suspend fun restoreBrightnessIfNeeded(value: Int) {
        if(value>=0) try { postBrightness(value) } catch(_: TwinklyException) {}
    }

    /**
     * Turns off the brightness filter, so the light next comes on at full brightness from any app.
     * Unlike writing a brightness value, this does not turn an off light on.
     */
    private suspend fun postFullBrightness() {
        request("led/out/brightness","POST",JSONObject().put("mode","disabled"))
        brightness=FULL
    }

    /** After Sleep the light comes back at full brightness, however it is next turned on. */
    private suspend fun turnOffForSleep() {
        rememberOnMode()
        postMode("off")
        postFullBrightness()
    }

    private suspend fun postOnMode() {
        val mode=lastOnMode ?: "movie"
        try { postMode(mode) } catch(e: TwinklyException) {
            // Movie and playlist modes fail when nothing is saved on the light,
            // but built-in effects are always available.
            if(e.network || mode=="effect") throw e
            postMode("effect")
        }
    }

    suspend fun turnOn() {
        cancelFade()
        restoreBrightnessIfNeeded(takeBrightnessToRestore())
        postOnMode()
    }

    suspend fun turnOff() {
        cancelFade()
        if(restoreBrightness>=0) {
            // Turning off during Sleep finishes it.
            setPendingBrightness(-1)
            turnOffForSleep()
            return
        }
        rememberOnMode()
        postMode("off")
    }

    suspend fun adjustBrightness(delta: Int) {
        cancelFade()
        refreshState()
        val target=(max(0,brightness)+delta).coerceIn(0,FULL)
        val on=isOn
        setPendingBrightness(-1)
        when {
            !on && delta<0 -> {} // Writing a brightness would turn the light on.
            !on -> { postBrightness(max(target,Twinkly.STEP)); postOnMode() } // The write turns it on; then restore its effect.
            target==0 -> turnOff() // Dimming past the lowest step turns it off at that step, so it comes back visible.
            else -> postBrightness(target)
        }
    }

    private suspend fun findMovieId(effect: TwinklyEffect, refetch: Boolean): Int {
        effects.firstOrNull { it.id==effect.id && it.movieId!=null }?.let { return it.movieId!! }
        // The light may have been given the same effect under a different id.
        if(effect.name.isNotEmpty()) effects.firstOrNull { it.name==effect.name && it.movieId!=null }?.let { return it.movieId!! }
        if(!refetch) throw TwinklyException("Effect is not saved on this light",code=MISSING)
        fetchEffects()
        return findMovieId(effect,false)
    }

    /** Confirms the light has [effect] before anything is written. Returns the movie id to select, if any. */
    private suspend fun resolveEffect(effect: TwinklyEffect, refetch: Boolean=true): Int? {
        if(effect.id=="movie") return null
        if(effect.kind=="movie") return findMovieId(effect,refetch)
        if(effects.isEmpty() || effects.any { it.id==effect.id }) return null
        if(!refetch) throw TwinklyException("Effect is not available on this light",code=MISSING)
        fetchEffects()
        return resolveEffect(effect,false)
    }

    /** A light without [effect] is left alone: nothing written, any fade and saved brightness kept. */
    suspend fun playEffect(effect: TwinklyEffect) {
        val movieId=resolveEffect(effect)
        cancelFade()
        restoreBrightnessIfNeeded(takeBrightnessToRestore())
        when {
            effect.kind=="playlist" -> postMode("playlist")
            effect.kind=="effect" -> { request("led/effects/current","POST",JSONObject().put("effect_id",effect.index)); postMode("effect") }
            movieId==null -> postMode("movie")
            else -> { request("movies/current","POST",JSONObject().put("id",movieId)); postMode("movie") }
        }
        currentEffectName=effect.displayName
        currentEffectId=effect.id
        rememberOnMode()
        host.changed()
    }

    // Sleep

    /** Starts a fade and returns; the fade continues in the background. */
    suspend fun sleep(seconds: Int) {
        // Sleeping again mid-fade keeps the brightness from before the first Sleep.
        val (original,generation)=synchronized(this) { val start=if(fade!=null) fadeStart else -1; stopFade(); start to fadeGeneration }
        refreshState()
        // Another command (or another Sleep) arrived while reading the light's state.
        if(synchronized(this) { fadeGeneration!=generation }) return
        if(!isOn) return
        val start=if(brightness>0) brightness else FULL
        val restoreTarget=if(original>=0) original else start
        if(seconds<=0 || start<=SLEEP_FLOOR) {
            turnOffForSleep()
            return
        }
        // Twinkly has no transition time, so step the brightness down ourselves,
        // to a floor that stays visible if the light is next turned on elsewhere.
        val range=start-SLEEP_FLOOR
        val interval=max(0.25,seconds.toDouble()/range)
        val steps=max(1,(seconds/interval).roundToInt())
        synchronized(this) {
            if(fadeGeneration!=generation) return
            stopFade()
            val fadeGeneration=fadeGeneration
            fadeStart=restoreTarget
            fade=host.scope.launch { fadeSteps(fadeGeneration,start,range,interval,steps) }
        }
    }

    private suspend fun fadeSteps(generation: Int, start: Int, range: Int, interval: Double, steps: Int) {
        // Checked again once this light's earlier requests finish, so a cancelled fade writes nothing more.
        val active={ synchronized(this) { fadeGeneration==generation } }
        val began=System.nanoTime()
        for(step in 1..steps) {
            delay(max(0L,(began+(step*interval*1e9).toLong()-System.nanoTime())/1_000_000))
            if(!active()) return
            if(step>=steps) {
                // The fade is over, so nothing is left to restore. A command arriving now runs after
                // these writes, and the light it turns on comes on at full brightness.
                if(synchronized(this) { if(fadeGeneration==generation) { fade=null; true } else false })
                    try { turnOffForSleep() } catch(_: TwinklyException) {}
                return
            }
            val value=(start-range*(step.toDouble()/steps)).roundToInt()
            try { postBrightness(max(SLEEP_FLOOR,value),active) } catch(_: TwinklySkipped) { return } catch(_: TwinklyException) {}
        }
    }

    private fun stopFade() { fade?.cancel(); fade=null; fadeGeneration++ }

    /** Stops a running fade; its starting brightness is restored when the light next turns on. */
    fun cancelFade() {
        // Bumping the generation also stops a Sleep that is still reading the light's state.
        val start=synchronized(this) { if(fade==null) { fadeGeneration++; return }; stopFade(); fadeStart }
        setPendingBrightness(start)
    }

    internal companion object {
        const val FULL=100
        const val SLEEP_FLOOR=5
        const val MISSING=-4
        private val random=SecureRandom()
        fun from(host: Twinkly, json: JSONObject?): TwinklyLight? {
            val id=json?.text("id") ?: return null
            val ip=json.text("ip") ?: return null
            return TwinklyLight(host,id,ip).apply { restore(json) }
        }
    }
}

fun interface TwinklyFinder { suspend fun discover(known: List<String>): List<TwinklyFound> }

/**
 * A Twinkly sync group ("twinkly:<uid>", read from the lights; only its name can change here)
 * or a group made in Turn Touch ("group:<uuid>").
 */
data class TwinklyGroup(val id: String, val name: String, val lights: List<String>) {
    val custom get()=id.startsWith("group:")
    fun json(): JSONObject=JSONObject().put("id",id).put("name",name).put("lights",JSONArray(lights))
}

/**
 * Every light found by a search is saved; each action controls all of them unless its
 * options pick specific lights. [offline] is the demo: nothing is sent to any network.
 */
class Twinkly(
    private val storage: Storage,
    internal val http: TwinklyHttp=TwinklyHttp(),
    private val finder: TwinklyFinder=TwinklyFinder { emptyList() },
    internal val scope: CoroutineScope=CoroutineScope(SupervisorJob()+Dispatchers.IO),
    private val offline: Boolean=false,
    private val clock: ()->Long=System::currentTimeMillis,
) {
    /** Keys: "lights" (JSON array), "groups" (JSON array of custom groups), "groupNames" (JSON object). */
    interface Storage { fun load(key: String): String?; fun save(key: String, value: String) }
    enum class State { NotConnected, Searching, Connected }

    private val lights=mutableListOf<TwinklyLight>() // Guarded by itself
    private val customGroups=mutableListOf<TwinklyGroup>() // Guarded by lights
    private val groupNames=mutableMapOf<String,String>() // Guarded by lights
    private val storeLock=Any()
    private val saved=mutableMapOf<String,String>()
    private var lastRediscovery=0L
    private var lastRefresh=0L
    @Volatile var state=State.NotConnected; private set
    @Volatile var lastSearchMessage: String?=null; private set
    @Volatile var revision=0; private set
    /** Called from any thread when the list of lights, a light's state, or the search state changes. */
    @Volatile var onChange: (()->Unit)?=null
    internal var rediscovery: Job?=null; private set

    init {
        val json=runCatching { JSONArray(storage.load("lights") ?: "[]") }.getOrDefault(JSONArray())
        for(i in 0 until json.length()) TwinklyLight.from(this,json.optJSONObject(i))?.let { lights+=it }
        if(lights.isNotEmpty()) state=State.Connected
        val groups=runCatching { JSONArray(storage.load("groups") ?: "[]") }.getOrDefault(JSONArray())
        for(i in 0 until groups.length()) {
            val group=groups.optJSONObject(i) ?: continue
            val id=group.text("id") ?: continue
            val members=group.optJSONArray("lights") ?: JSONArray()
            customGroups+=TwinklyGroup(id,group.opt("name") as? String ?: "",(0 until members.length()).mapNotNull { members.opt(it) as? String })
        }
        val names=runCatching { JSONObject(storage.load("groupNames") ?: "{}") }.getOrDefault(JSONObject())
        for(key in names.keys()) names.text(key)?.let { groupNames[key]=it }
    }

    val devices: List<TwinklyLight> get()=synchronized(lights) { lights.toList() }

    internal fun changed() { revision++; onChange?.invoke() }

    internal fun store() {
        synchronized(storeLock) {
            save("lights",JSONArray(devices.map { it.json() }).toString())
            val (groups,names)=synchronized(lights) { customGroups.map { it.json() } to groupNames.toMap() }
            save("groups",JSONArray(groups).toString())
            save("groupNames",JSONObject(names).toString())
        }
    }

    private fun save(key: String,json: String) {
        if(saved[key]==json) return
        saved[key]=json
        try { storage.save(key,json) } catch(e: Exception) { android.util.Log.w("TurnTouch","Could not save Twinkly $key",e) }
    }

    internal fun merge(found: List<TwinklyFound>, addNew: Boolean=true) {
        synchronized(lights) {
            for(device in found) {
                val light=lights.firstOrNull { it.id==device.id } ?: if(addNew) TwinklyLight(this,device.id,device.ip).also { lights+=it } else continue
                light.ip=device.ip; light.name=device.name; light.product=device.product; light.leds=device.leds
            }
            lights.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        }
    }

    private suspend fun find(known: List<String>): List<TwinklyFound> =
        try { finder.discover(known) } catch(e: CancellationException) { throw e } catch(e: Exception) {
            android.util.Log.w("TurnTouch","Twinkly search failed",e); emptyList()
        }

    fun search(): Job? {
        synchronized(this) { if(state==State.Searching) return null; state=State.Searching; lastSearchMessage=null }
        changed()
        return scope.launch {
            val found=find(devices.map { it.ip })
            synchronized(this@Twinkly) { lastRediscovery=clock(); lastRefresh=0L }
            merge(found); store()
            state=if(devices.isEmpty()) State.NotConnected else State.Connected
            if(found.isEmpty()) lastSearchMessage=tr("No Twinkly lights found")
            if(offline) devices.filter { !it.checked }.forEach { it.simulate("movie",70) }
            changed()
            refreshDevices()?.join()
        }
    }

    /** Reads each light's state and effects. Repeated calls within 10 seconds are skipped unless [force]d. */
    fun refreshDevices(force: Boolean=false, includeEffects: Boolean=true): Job? {
        if(offline) return null
        synchronized(this) {
            val now=clock()
            if(!force && lastRefresh!=0L && now-lastRefresh<10_000) return null
            lastRefresh=now
        }
        val targets=devices
        return scope.launch {
            targets.map { light -> launch { try { light.refreshState(); if(includeEffects) light.fetchDetails() } catch(_: TwinklyException) {} } }.joinAll()
        }
    }

    suspend fun refreshEffects(targets: List<TwinklyLight>) {
        if(offline) return
        coroutineScope { targets.map { async { try { it.fetchEffects() } catch(_: TwinklyException) {} } }.awaitAll() }
    }

    internal fun unreachable(light: TwinklyLight) {
        // The router may have given the light a new address. Look again, but not too often.
        if(offline) return
        synchronized(this) {
            if(state==State.Searching) return
            val now=clock()
            if(lastRediscovery!=0L && now-lastRediscovery<60_000) return
            lastRediscovery=now
        }
        android.util.Log.i("TurnTouch","Twinkly $light is not responding, looking for it on the network")
        rediscovery=scope.launch {
            // Only follow saved lights to new addresses; adding lights is up to the person searching.
            merge(find(emptyList()),addNew=false); store(); changed()
        }
    }

    fun forget(light: TwinklyLight) {
        light.cancelFade()
        synchronized(lights) { lights.removeAll { it.id==light.id } }
        store()
        if(state==State.Connected && devices.isEmpty()) state=State.NotConnected
        changed()
    }

    // Groups

    /** Twinkly sync groups with two or more saved lights, then groups made in Turn Touch. */
    val groups: List<TwinklyGroup> get() {
        val all=devices
        val (custom,names)=synchronized(lights) { customGroups.toList() to groupNames.toMap() }
        val synced=all.mapNotNull { it.groupId }.distinct().mapNotNull { id ->
            val members=all.filter { it.groupId==id }
            // Twinkly keeps group names in its app, so a name chosen here is stored here.
            if(members.size<2) null else TwinklyGroup(id,names[id] ?: members.joinToString(" + ") { it.shortName },members.map { it.id })
        }
        return synced+custom
    }

    fun devicesIn(group: TwinklyGroup)=devices.filter { it.id in group.lights }

    /**
     * Renames a Twinkly group (a blank name goes back to its lights' names), or creates or
     * updates a Turn Touch group, which needs at least one light. Returns the group's id.
     */
    fun saveGroup(name: String,lightIds: List<String>,groupId: String?=null): String {
        val trimmed=name.trim()
        val id=if(groupId!=null && groupId.startsWith("twinkly:")) {
            synchronized(lights) { if(trimmed.isEmpty()) groupNames.remove(groupId) else groupNames[groupId]=trimmed }
            groupId
        } else {
            require(lightIds.isNotEmpty()) { "A group needs at least one light" }
            val group=TwinklyGroup(groupId ?: "group:${java.util.UUID.randomUUID().toString().uppercase()}",trimmed.ifEmpty { tr("Group") },lightIds)
            synchronized(lights) {
                val index=customGroups.indexOfFirst { it.id==group.id }
                if(index<0) customGroups+=group else customGroups[index]=group
            }
            group.id
        }
        store(); changed()
        return id
    }

    /** Only groups made in Turn Touch can be deleted; Twinkly groups change in the Twinkly app. */
    fun deleteGroup(group: TwinklyGroup) {
        if(!group.custom) return
        synchronized(lights) { customGroups.removeAll { it.id==group.id } }
        store(); changed()
    }

    // Selections hold light ids and group ids.

    /** The saved lights and the current lights of the saved groups. */
    fun devicesMatching(ids: Collection<String>): List<TwinklyLight> {
        val wanted=ids.toMutableSet()
        groups.filter { it.id in ids }.forEach { wanted+=it.lights }
        return devices.filter { it.id in wanted }
    }

    /** A missing selection, or one matching no saved light, means every light. */
    fun devicesFor(selection: String?): List<TwinklyLight> {
        val ids=selectionIds(selection) ?: return devices
        return devicesMatching(ids).ifEmpty { devices }
    }

    /** The saved list of light and group ids, or null when the action controls every light. */
    fun savedSelection(value: String?): List<String>? = selectionIds(value)?.takeIf { devicesMatching(it).isNotEmpty() }

    /**
     * The option value after ticking or unticking a light or group: null for every light. Ticking a
     * group while every light is selected narrows to that group. A change that would leave no light
     * returns [value] unchanged.
     */
    fun toggleSelection(value: String?,id: String,on: Boolean): String? {
        val all=devices.map { it.id }
        val isGroup=id.startsWith("twinkly:") || id.startsWith("group:")
        val items=(savedSelection(value) ?: if(isGroup) emptyList() else all).toMutableList()
        if(on) { if(id !in items) items+=id } else items.remove(id)
        if(devicesMatching(items).isEmpty()) return value
        // Saving no selection means every light, including lights found later.
        return if(items.toSet()==all.toSet()) null else selectionValue(items)
    }

    fun effectsFor(targets: List<TwinklyLight>): List<TwinklyEffect> =
        TwinklyEffect.sorted(targets.flatMap { it.effects }.distinctBy { it.id }.map { TwinklyEffect(it.id,it.displayName) })

    // Actions

    suspend fun run(action: String, options: Map<String,String>, doubleTap: Boolean=false) {
        val targets=devicesFor(options[DEVICES])
        if(targets.isEmpty()) throw TwinklyException(tr("No Twinkly lights yet. Open Twinkly options to find them."))
        when(action) {
            "Toggle" -> {
                coroutineScope { targets.map { async { try { it.refreshState() } catch(_: TwinklyException) {} } }.awaitAll() }
                // Lights toggle together: if any is on, turn them all off.
                val anyOn=targets.any { it.reachable && it.isOn }
                each(targets) { light -> if(!light.reachable) throw TwinklyException("Not responding",network=true); if(anyOn) light.turnOff() else light.turnOn() }
            }
            "NextEffect" -> {
                // Steps through the effects the lights share, from what the first lit light plays.
                coroutineScope { targets.map { async { try { it.refreshState() } catch(_: TwinklyException) {} } }.awaitAll() }
                val effects=effectsFor(targets)
                if(effects.isEmpty()) throw TwinklyException(tr("No effects found yet. Make sure your lights are on the network, then refresh."))
                val current=targets.firstOrNull { it.reachable && it.isOn && it.currentEffectId!=null }?.currentEffectId
                val index=effects.indexOfFirst { it.id==current }
                val offset=if(doubleTap) -1 else 1
                val next=effects[if(index<0) (if(offset>0) 0 else effects.lastIndex) else Math.floorMod(index+offset,effects.size)]
                each(targets) { light -> if(!light.reachable) throw TwinklyException("Not responding",network=true); light.playEffect(next) }
            }
            "TurnOn" -> each(targets) { it.turnOn() }
            "TurnOff" -> each(targets) { it.turnOff() }
            "Effect" -> {
                val key=if(doubleTap) DOUBLE_EFFECT else EFFECT
                val chosen=options[key]?.takeIf { it.isNotBlank() }
                val effect=if(chosen!=null) TwinklyEffect(chosen,options[if(doubleTap) DOUBLE_EFFECT_TITLE else EFFECT_TITLE].orEmpty()) else {
                    // Not chosen yet: the options panel's default, in the picker's order.
                    val effects=effectsFor(targets)
                    if(effects.isEmpty()) throw TwinklyException(tr("No effects found yet. Make sure your lights are on the network, then refresh."))
                    effects[min(if(doubleTap) 1 else 0,effects.size-1)]
                }
                each(targets) { it.playEffect(effect) }
            }
            "RaiseBrightness" -> each(targets) { it.adjustBrightness(if(doubleTap) STEP*2 else STEP) }
            "LowerBrightness" -> each(targets) { it.adjustBrightness(-(if(doubleTap) STEP*2 else STEP)) }
            "Sleep" -> {
                val seconds=(if(doubleTap) options[DOUBLE_DURATION]?.toIntOrNull() ?: 2 else options[DURATION]?.toIntOrNull() ?: 30).coerceAtLeast(0)
                each(targets) { it.sleep(seconds) }
            }
            else -> throw TwinklyException(tr("Choose a Twinkly action"))
        }
    }

    /** Runs [command] on every light at once and reports the lights that failed. */
    private suspend fun each(targets: List<TwinklyLight>, command: suspend (TwinklyLight)->Unit) {
        val failures=coroutineScope {
            targets.map { light -> async { try { command(light); null } catch(e: TwinklyException) { light to e } } }.awaitAll().filterNotNull()
        }
        // A light without the chosen effect is left alone on purpose.
        val reported=failures.filter { it.second.code!=TwinklyLight.MISSING }
        if(reported.isEmpty() && failures.size==targets.size && failures.isNotEmpty()) throw TwinklyException(tr("These lights don't have that effect. Refresh effects in this button's options."))
        if(reported.isNotEmpty()) throw TwinklyException(reported.joinToString("; ") { (light,error) ->
            if(error.network) tr("{0} is not responding", light.name) else tr("{0} rejected the command", light.name)
        })
    }

    companion object {
        const val DEVICES="twinklyDevices"
        const val EFFECT="twinklyEffect"
        const val EFFECT_TITLE="twinklyEffectTitle"
        const val DOUBLE_EFFECT="doubleTapTwinklyEffect"
        const val DOUBLE_EFFECT_TITLE="doubleTapTwinklyEffectTitle"
        const val DURATION="twinklyDuration"
        const val DOUBLE_DURATION="twinklyDoubleTapDuration"
        const val STEP=10
        /** Actions whose options pick a separate double-tap effect or duration. */
        val pairedActions=setOf("TTModeTwinklyEffect","TTModeTwinklySleep")

        fun selectionIds(value: String?): List<String>? = value?.takeIf { it.isNotBlank() }?.let { text ->
            runCatching { JSONArray(text).let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String }.distinct() } }.getOrNull()
        }
        fun selectionValue(ids: List<String>): String=JSONArray(ids).toString()

        fun effectTitle(options: Map<String,String>, doubleTap: Boolean): String? {
            val id=options[if(doubleTap) DOUBLE_EFFECT else EFFECT]?.takeIf { it.isNotBlank() } ?: return null
            return TwinklyEffect(id,options[if(doubleTap) DOUBLE_EFFECT_TITLE else EFFECT_TITLE].orEmpty()).displayName
        }
        /** Titles for a double tap that differs from the single tap's. */
        fun doubleTitle(binding: Binding): String?=when(binding.action) {
            "TTModeTwinklyEffect" -> effectTitle(binding.options,true) ?: tr("Effect 2")
            "TTModeTwinklyNextEffect" -> tr("Previous effect")
            "TTModeTwinklySleep" -> tr("Sleep fast")
            else -> null
        }
        fun durationText(seconds: Int)=when {
            seconds==0 -> tr("Immediate")
            seconds==1 -> tr("1 second")
            seconds<60 -> tr("{0} seconds", seconds)
            seconds<120 -> tr("1 minute")
            else -> tr("{0} minutes", seconds/60)
        }
    }
}

/**
 * Twinkly answers a UDP broadcast of "\u0001discover" on port 5555; it does not advertise
 * over Bonjour. When nothing answers, every address on the local /24 networks is asked for
 * its gestalt instead. Saved addresses are probed directly, so saved lights are found even
 * when broadcasts are filtered.
 */
open class TwinklyDiscovery(private val context: Context?, private val http: TwinklyHttp=TwinklyHttp(), private val port: Int=5555, private val listenMillis: Long=3000): TwinklyFinder {
    override suspend fun discover(known: List<String>): List<TwinklyFound> = withContext(Dispatchers.IO) {
        val answered=broadcast()
        android.util.Log.i("TurnTouch","Twinkly broadcast answered by $answered")
        val addresses=(answered+known).distinct()
        val devices=describe(addresses,3000,8)
        if(answered.isNotEmpty()) return@withContext devices
        // Nothing answered the broadcast: ask every address on the local networks.
        val scan=sweepAddresses().filter { it !in addresses }
        android.util.Log.i("TurnTouch","Twinkly scanning ${scan.size} addresses")
        (devices+describe(scan,1500,40)).distinctBy { it.id }
    }

    /** IPv4 addresses and prefix lengths of Wi-Fi and Ethernet networks (all non-loopback interfaces without a context). */
    internal open fun localAddresses(): List<Pair<Inet4Address,Int>> {
        context?.getSystemService(ConnectivityManager::class.java)?.let { manager ->
            @Suppress("DEPRECATION") val networks=manager.allNetworks
            return networks.filter { network ->
                val capabilities=manager.getNetworkCapabilities(network) ?: return@filter false
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            }.flatMap { manager.getLinkProperties(it)?.linkAddresses.orEmpty() }
                .mapNotNull { link -> (link.address as? Inet4Address)?.let { it to link.prefixLength } }
        }
        return NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .flatMap { it.interfaceAddresses }
            .mapNotNull { a -> (a.address as? Inet4Address)?.let { it to a.networkPrefixLength.toInt() } }
    }

    internal open fun broadcastTargets(): List<InetAddress> {
        val targets=linkedSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        for((address,prefix) in localAddresses()) {
            if(prefix !in 1..30) continue
            val bits=address.address.fold(0) { value,byte -> (value shl 8) or (byte.toInt() and 255) }
            val broadcast=bits or (-1 ushr prefix)
            targets+=InetAddress.getByAddress(ByteArray(4) { (broadcast ushr (24-8*it)).toByte() })
        }
        return targets.toList()
    }

    internal open fun sweepAddresses(): List<String> =
        localAddresses().filter { it.second<32 }.map { it.first.hostAddress!!.substringBeforeLast('.') }.distinct()
            .flatMap { prefix -> (1..254).map { "$prefix.$it" } }

    /** Blocking. Returns the addresses that answered. */
    internal fun broadcast(targets: List<InetAddress> = broadcastTargets()): List<String> {
        val lock=context?.applicationContext?.getSystemService(WifiManager::class.java)?.createMulticastLock("turntouch-twinkly")?.apply { setReferenceCounted(false); acquire() }
        try {
            DatagramSocket().use { socket ->
                socket.broadcast=true; socket.soTimeout=250
                val message=byteArrayOf(1)+"discover".toByteArray()
                val found=linkedSetOf<String>()
                val deadline=System.currentTimeMillis()+listenMillis
                var nextSend=0L
                while(System.currentTimeMillis()<deadline) {
                    // UDP is lossy, so repeat the broadcast once a second while listening.
                    if(System.currentTimeMillis()>=nextSend) {
                        for(target in targets) try { socket.send(DatagramPacket(message,message.size,target,port)) } catch(_: IOException) {}
                        nextSend=System.currentTimeMillis()+1000
                    }
                    val packet=DatagramPacket(ByteArray(512),512)
                    try {
                        socket.receive(packet)
                        // A reply is the light's IP (4 bytes), "OK", then its Twinkly_XXXXXX id.
                        if(packet.length>=6 && packet.data[4]=='O'.code.toByte() && packet.data[5]=='K'.code.toByte()) packet.address.hostAddress?.let { found+=it }
                    } catch(_: SocketTimeoutException) {}
                }
                return found.toList()
            }
        } catch(e: IOException) {
            android.util.Log.w("TurnTouch","Twinkly broadcast failed",e); return emptyList()
        } finally { lock?.release() }
    }

    internal suspend fun describe(addresses: List<String>, timeoutMillis: Int, concurrency: Int): List<TwinklyFound> = coroutineScope {
        val permits=Semaphore(concurrency)
        addresses.map { address -> async(Dispatchers.IO) { permits.withPermit {
            try { TwinklyFound.from(http.exchange(address,"gestalt",timeoutMillis=timeoutMillis).checked(),address) } catch(_: TwinklyException) { null }
        } } }.awaitAll().filterNotNull().distinctBy { it.id }
    }
}
