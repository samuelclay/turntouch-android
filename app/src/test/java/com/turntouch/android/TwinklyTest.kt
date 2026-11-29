package com.turntouch.android

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.*
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * A loopback Twinkly modelling the parts of the local API (http://<ip>/xled/v1) that Turn Touch
 * uses, as the owner's Gen2 lights on firmware 2.11.0 behave: one valid token at a time, a
 * Twinkly "code" in every JSON reply, and an off light turning on when its brightness, effect
 * or movie is written. Every request is recorded with the test step that sent it.
 */
class FakeTwinkly(val name: String, val mac: String, var movies: List<Pair<String,String>>, var mode: String,
                  var brightnessEnabled: Boolean=true, var brightness: Int=80, var effects: Int=5, var playlist: List<String> = emptyList()) {
    data class Request(val step: String, val method: String, val path: String, val body: Map<String,Any?>?)
    val requests=mutableListOf<Request>()
    val violations=mutableListOf<String>()
    @Volatile var step="setup"
    var token: String?=null
    var logins=0
    var currentMovie=0
    var currentEffect=0
    /** Replaces the reply to GET movies with this HTTP status, like old firmware (404) or a failing light. */
    var moviesStatus: Int?=null
    /** Twinkly sync group reported by GET summary: uid to "master" or "slave". */
    var group: Pair<String,String>?=null
    /** When set, the next GET led/mode counts this down on arrival and waits for [releaseModeRead] before replying. */
    @Volatile var holdModeRead: java.util.concurrent.CountDownLatch?=null
    val releaseModeRead=java.util.concurrent.CountDownLatch(1)
    private val server=ServerSocket(0,50,InetAddress.getByName("127.0.0.1"))
    private val pool=Executors.newCachedThreadPool()
    val address="127.0.0.1:${server.localPort}"

    init {
        thread(isDaemon=true) {
            while(true) { val socket=try { server.accept() } catch(_: IOException) { break }; pool.execute { serve(socket) } }
        }
    }
    fun stop() { server.close(); pool.shutdownNow() }

    private fun line(input: InputStream): String? {
        val text=StringBuilder()
        while(true) {
            val c=input.read()
            if(c<0) return if(text.isEmpty()) null else text.toString()
            if(c=='\n'.code) return text.toString().trimEnd('\r')
            text.append(c.toChar())
        }
    }

    private fun serve(socket: Socket)=socket.use {
        socket.soTimeout=5000
        val input=socket.getInputStream().buffered()
        val request=line(input)?.split(" ") ?: return@use
        val headers=mutableMapOf<String,String>()
        while(true) {
            val header=line(input) ?: return@use
            if(header.isEmpty()) break
            val colon=header.indexOf(':')
            if(colon>0) headers[header.substring(0,colon).trim().lowercase()]=header.substring(colon+1).trim()
        }
        val body=ByteArray(headers["content-length"]?.toIntOrNull() ?: 0)
        var read=0
        while(read<body.size) { val n=input.read(body,read,body.size-read); if(n<0) break; read+=n }
        val (status,text)=handle(request[0],URI(request[1]).path.removePrefix("/xled/v1/"),headers["x-auth-token"],body)
        val bytes=text.toByteArray()
        socket.getOutputStream().apply {
            write("HTTP/1.1 $status Fake\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes); flush()
        }
    }

    private fun ok(extra: JSONObject=JSONObject())=200 to extra.put("code",1000).toString()

    // One request at a time, like the lights' small HTTP server.
    @Synchronized private fun handle(method: String,path: String,authToken: String?,raw: ByteArray): Pair<Int,String> {
        val body=if(raw.isEmpty())null else JSONObject(String(raw))
        requests+=Request(step,method,path,body?.let { json -> json.keys().asSequence().associateWith { json.get(it) } })
        fun violation(message: String): Pair<Int,String> { violations+="$path: $message"; return 400 to """{"code":1101}""" }
        when(path) {
            "gestalt" -> return ok(JSONObject().put("product_name","Twinkly").put("device_name",name).put("mac",mac)
                .put("hw_id",mac.takeLast(8).replace(":","")).put("number_of_led",100).put("product_code","TWKFIXTURE").put("uuid","UUID-$mac"))
            "login" -> {
                if(body?.optString("challenge")?.length!=44) return violation("challenge must be 32 random bytes in base64")
                logins++
                // A new login invalidates the previous token, as on real lights.
                token="token-$logins"
                return ok(JSONObject().put("authentication_token",token).put("authentication_token_expires_in",14400).put("challenge-response","fixture-response"))
            }
        }
        if(authToken!=token) return 401 to "Invalid Token"
        if(path=="verify") return if(body?.optString("challenge-response")=="fixture-response")ok() else violation("verify needs the challenge response")
        // Real lights switch on when their brightness or effect is written while off, except when
        // dimming is turned off ({"mode":"disabled"}, verified on firmware 2.11.0).
        val noDimming=path=="led/out/brightness" && body!=null && body.length()==1 && body.optString("mode")=="disabled"
        if(method=="POST" && mode=="off" && !noDimming && path in listOf("led/out/brightness","led/effects/current","movies/current")) mode=if(movies.isNotEmpty())"movie" else "effect"
        return when(path) {
            "led/mode" -> if(method=="GET") {
                holdModeRead?.let { arrived -> holdModeRead=null; arrived.countDown(); releaseModeRead.await(5,java.util.concurrent.TimeUnit.SECONDS) }
                val json=JSONObject().put("mode",mode)
                if(mode=="movie" && movies.isNotEmpty()) json.put("id",currentMovie).put("unique_id",movies[currentMovie].first).put("name",movies[currentMovie].second)
                ok(json)
            } else {
                val requested=body!!.getString("mode")
                if((requested=="movie" && movies.isEmpty()) || (requested=="playlist" && playlist.isEmpty())) 200 to """{"code":1104}"""
                else { mode=requested; ok(JSONObject().put("mode",mode)) }
            }
            "led/out/brightness" -> if(method=="GET") ok(JSONObject().put("value",brightness).put("mode",if(brightnessEnabled)"enabled" else "disabled")) else {
                if(noDimming) { brightnessEnabled=false; return ok() }
                if(body!!.optString("mode")!="enabled" || body.optString("type")!="A") return violation("brightness needs mode enabled and type A")
                brightnessEnabled=true; brightness=body.getInt("value"); ok()
            }
            "movies" -> moviesStatus?.let { it to """{"code":1104}""" } ?: ok(JSONObject().put("movies",JSONArray(movies.mapIndexed { i,(uid,title) ->
                JSONObject().put("id",i).put("unique_id",uid).put("name",title).put("descriptor_type","rgb_raw").put("leds_per_frame",100).put("frames_number",10).put("fps",25)
            })).put("available_frames",100).put("max_capacity",200))
            "movies/current" -> if(method=="GET") ok(JSONObject().put("id",currentMovie)) else {
                val id=body!!.getInt("id"); if(id !in movies.indices) return violation("no movie $id")
                currentMovie=id; ok()
            }
            "summary" -> ok(JSONObject().put("led_mode",JSONObject().put("mode",mode)).put("group",group?.let { (uid,role) ->
                JSONObject().put("mode",role).put("uid",uid).put("offset",0).put("size",300) } ?: JSONObject().put("mode","none")))
            "playlist" -> ok(JSONObject().put("unique_id","P1").put("name",if(playlist.isEmpty())"" else "Evening")
                .put("entries",JSONArray(playlist.mapIndexed { i,uid -> JSONObject().put("id",i).put("unique_id",uid).put("duration",30) })))
            "led/effects" -> ok(JSONObject().put("effects_number",effects).put("unique_ids",JSONArray((1..effects).map { "00000000-0000-0000-0000-%012d".format(it) })))
            "led/effects/current" -> if(method=="GET") ok(JSONObject().put("preset_id",currentEffect)) else {
                val id=body!!.getInt("effect_id"); if(id !in 0 until effects) return violation("no effect $id")
                currentEffect=id; ok()
            }
            else -> 404 to """{"code":1104}"""
        }
    }

    @Synchronized fun requests(step: String)=requests.filter { it.step==step }.map { it.path }
    /** Writes that change the light: every POST except logging in. */
    @Synchronized fun writes(step: String)=requests.filter { it.step==step && it.method=="POST" && it.path !in listOf("login","verify") }.map { it.path to it.body }
}

private fun off()="led/mode" to mapOf("mode" to "off")
private fun mode(value: String)="led/mode" to mapOf("mode" to value)
private fun brightness(value: Int)="led/out/brightness" to mapOf("mode" to "enabled","type" to "A","value" to value)
private fun fullBrightness()="led/out/brightness" to mapOf("mode" to "disabled")

class TwinklyTest {
    private class MemoryStorage: Twinkly.Storage {
        val values=java.util.concurrent.ConcurrentHashMap<String,String>()
        /** The saved lights. */
        val value get()=values["lights"]
        override fun load(key: String)=values[key]
        override fun save(key: String,value: String) { values[key]=value }
    }

    // Fixture lights as in the Mac harness: A is on with two movies, B is off at full
    // brightness with one movie, C is off with no movies (only built-in effects).
    private val a=FakeTwinkly("Fixture A","AA:00:00:00:00:0A",listOf("M1" to "Miaka","M2" to "Snow"),"movie",brightness=80)
    private val b=FakeTwinkly("Fixture B","AA:00:00:00:00:0B",listOf("M1" to "Miaka"),"off",brightnessEnabled=false,brightness=100)
    private val c=FakeTwinkly("Fixture C","AA:00:00:00:00:0C",emptyList(),"off",brightness=50)
    private val fakes=listOf(a,b,c)
    private val storage=MemoryStorage()
    private var now=1_000_000L
    private val discoveries=mutableListOf<List<String>>()
    private var discovered: List<TwinklyFound> = emptyList()
    private val twinkly=Twinkly(storage,finder={ known -> synchronized(discoveries) { discoveries+=listOf(known) }; discovered },clock={ now })

    @After fun tearDown() {
        twinkly.scope.cancel()
        fakes.forEach { it.stop() }
        fakes.forEach { assertEquals("${it.name} saw invalid requests",emptyList<String>(),it.violations) }
    }

    private fun step(name: String) { fakes.forEach { it.step=name } }
    private fun light(fake: FakeTwinkly)=twinkly.devices.first { it.id==fake.mac.lowercase() }
    private fun describe(addresses: List<String>)=runBlocking { TwinklyDiscovery(null).describe(addresses,2000,8) }

    /** Saves the three fixtures, found by their gestalt. */
    private fun save(vararg lights: FakeTwinkly=arrayOf(a,b,c)) {
        step("gestalt")
        twinkly.merge(describe(lights.map { it.address }))
        twinkly.store()
        step("setup")
    }

    private fun run(action: String,options: Map<String,String> = emptyMap(),doubleTap: Boolean=false)=runBlocking {
        // Actions control every saved light, so never run one if anything but a fixture got saved.
        twinkly.devices.forEach { check(it.ip.startsWith("127.0.0.1:")) { "Refusing to control ${it.ip}" } }
        twinkly.run(action,options,doubleTap)
    }

    /** Waits for [fake]'s writes in [step] to end with [last]. */
    private fun awaitLastWrite(fake: FakeTwinkly,step: String,last: Pair<String,Map<String,Any?>>) {
        val deadline=System.currentTimeMillis()+15_000
        while(fake.writes(step).lastOrNull()!=last) { check(System.currentTimeMillis()<deadline) { "${fake.writes(step)}" }; Thread.sleep(20) }
    }

    private fun awaitFade(light: TwinklyLight) {
        val deadline=System.currentTimeMillis()+15_000
        while(light.fading) { check(System.currentTimeMillis()<deadline) { "Fade did not finish" }; Thread.sleep(20) }
    }

    @Test fun discoveryReadsGestaltWithoutLoggingInAndSavesLightsByName() {
        step("gestalt")
        val found=describe(listOf(c.address,a.address,b.address,"127.0.0.1:1"))
        assertEquals(setOf("aa:00:00:00:00:0a","aa:00:00:00:00:0b","aa:00:00:00:00:0c"),found.map { it.id }.toSet())
        assertEquals("Fixture B",found.first { it.id=="aa:00:00:00:00:0b" }.name)
        assertEquals(listOf("gestalt"),a.requests("gestalt"))
        twinkly.merge(found)
        assertNull("merging alone does not save",storage.value)
        twinkly.store()
        val saved=JSONArray(storage.value)
        assertEquals(listOf("Fixture A","Fixture B","Fixture C"),(0 until saved.length()).map { saved.getJSONObject(it).getString("name") })
        assertEquals(3,Twinkly(storage).devices.size)
        assertEquals(Twinkly.State.Connected,Twinkly(storage).state)
    }

    @Test fun rediscoveryFollowsSavedLightsToNewAddressesButAddsNoLights() {
        twinkly.merge(listOf(TwinklyFound("aa:00:00:00:00:0a","127.0.0.1:1","Fixture A",null,100)))
        discovered=describe(listOf(a.address,b.address))
        step("moved")
        val failure=runCatching { run("TurnOn") }.exceptionOrNull()
        assertEquals("Fixture A is not responding",failure?.message)
        runBlocking { twinkly.rediscovery!!.join() }
        assertEquals(listOf(emptyList<String>()),discoveries)
        assertEquals(listOf(a.address),twinkly.devices.map { it.ip })
        assertEquals(a.address,JSONArray(storage.value).getJSONObject(0).getString("ip"))
        // A light that keeps failing is looked for at most once a minute.
        twinkly.merge(listOf(TwinklyFound("aa:00:00:00:00:0a","127.0.0.1:1","Fixture A",null,100)),addNew=false)
        runCatching { run("TurnOn") }
        assertEquals(1,discoveries.size)
        now+=61_000
        runCatching { run("TurnOn") }
        runBlocking { twinkly.rediscovery!!.join() }
        assertEquals(2,discoveries.size)
        assertEquals(listOf("Fixture A"),twinkly.devices.map { it.name })
    }

    @Test fun searchSavesEveryLightFoundAndMergesByIdentifier() {
        discovered=describe(listOf(a.address,b.address))
        runBlocking { twinkly.search()!!.join() }
        assertEquals(listOf("Fixture A","Fixture B"),twinkly.devices.map { it.name })
        assertEquals(Twinkly.State.Connected,twinkly.state)
        assertEquals(listOf(emptyList<String>()),discoveries)
        // Searching again probes saved addresses and adds new lights without duplicating old ones.
        discovered=describe(listOf(b.address,c.address))
        runBlocking { twinkly.search()!!.join() }
        assertEquals(listOf(a.address,b.address),discoveries[1])
        assertEquals(listOf("Fixture A","Fixture B","Fixture C"),twinkly.devices.map { it.name })
        twinkly.forget(light(b))
        assertEquals(listOf("Fixture A","Fixture C"),Twinkly(storage).devices.map { it.name })
        discovered=emptyList()
        twinkly.forget(light(a)); twinkly.forget(light(c))
        runBlocking { twinkly.search()!!.join() }
        assertEquals(Twinkly.State.NotConnected,twinkly.state)
        assertEquals("No Twinkly lights found",twinkly.lastSearchMessage)
    }

    @Test fun refreshLogsInOnceAndReadsModeBrightnessAndMovieName() = runBlocking {
        save()
        step("refresh")
        light(a).refreshState(); light(b).refreshState()
        assertEquals(listOf("login","verify","led/mode","led/out/brightness"),a.requests("refresh"))
        assertEquals("movie",light(a).ledMode); assertEquals(80,light(a).brightness); assertEquals("Miaka",light(a).currentEffectName)
        assertEquals("On · Miaka · 80%",twinklyStatus(light(a)))
        // A disabled brightness filter means full brightness.
        assertEquals(100,light(b).brightness); assertFalse(light(b).isOn)
        assertEquals("Off",twinklyStatus(light(b)))
        assertEquals("Checking...",twinklyStatus(light(c)))
        a.mode="effect"; a.currentEffect=2
        light(a).refreshState()
        assertEquals("On · Built-in effect 3 · 80%",twinklyStatus(light(a)))
        assertFalse(storage.value!!.contains("token"))
    }

    @Test fun invalidTokenIsReplacedOnceAndRetried() = runBlocking {
        save()
        light(a).refreshState()
        step("token-rotation")
        a.token="someone-else" // Another app logged in.
        light(a).refreshState()
        assertEquals(listOf("led/mode","login","verify","led/mode","led/out/brightness"),a.requests("token-rotation"))
        assertTrue(light(a).reachable && light(a).stateKnown)
    }

    @Test fun simultaneousRequestsShareOneNewLogin() = runBlocking {
        save()
        light(a).refreshState()
        step("concurrent-login")
        a.token="someone-else"
        val logins=a.logins
        coroutineScope { repeat(3) { launch(Dispatchers.IO) { light(a).refreshState() } } }
        assertEquals(logins+1,a.logins)
        assertEquals(1,a.requests("concurrent-login").count { it=="login" })
        assertTrue(light(a).stateKnown)
    }

    @Test fun effectsListMoviesByNameThenBuiltInsAndSurviveSaving() = runBlocking {
        save()
        fakes.forEach { light(it).fetchEffects() }
        val names=twinkly.effectsFor(twinkly.devices).map { it.name }
        assertEquals(listOf("Miaka","Snow","Built-in effect 1","Built-in effect 2","Built-in effect 3","Built-in effect 4","Built-in effect 5"),names)
        assertEquals(7,Twinkly(storage).devices.first { it.name=="Fixture A" }.effects.size)
        // A playlist is offered only when it has entries.
        c.playlist=listOf("M9"); light(c).fetchEffects()
        assertEquals(TwinklyEffect("playlist","Evening"),light(c).effects.first())
        // Only a missing movie list (firmware before 2.5.6) means the light's single saved movie.
        b.moviesStatus=500
        assertTrue(runCatching { light(b).fetchEffects() }.isFailure)
        assertEquals(listOf("movie:M1"),light(b).effects.filter { it.kind=="movie" }.map { it.id })
        b.moviesStatus=404; light(b).fetchEffects()
        assertEquals(listOf("Saved effect"),light(b).effects.filter { it.kind=="movie" }.map { it.displayName })
        b.stop()
        assertTrue(runCatching { light(b).fetchEffects() }.isFailure)
        assertEquals(6,light(b).effects.size)
    }

    @Test fun toggleTurnsEveryLightOffWhenAnyIsOnThenRestoresTheirEffects() {
        save()
        step("toggle-off")
        run("Toggle")
        assertEquals(listOf("off","off","off"),fakes.map { it.mode })
        assertEquals(listOf(off()),a.writes("toggle-off"))
        assertEquals("movie",light(a).lastOnMode)
        step("toggle-on")
        run("Toggle")
        assertEquals(listOf("movie","movie","effect"),fakes.map { it.mode })
        // A light without movies falls back to built-in effects.
        assertEquals(listOf(mode("movie"),mode("effect")),c.writes("toggle-on"))
    }

    @Test fun selectionLimitsWhichLightsAnActionControls() {
        save()
        b.mode="movie"; c.mode="movie"
        step("selection")
        run("TurnOff",mapOf(Twinkly.DEVICES to Twinkly.selectionValue(listOf("aa:00:00:00:00:0b"))))
        assertEquals(listOf("movie","off","movie"),fakes.map { it.mode })
        assertEquals(emptyList<Any>(),a.writes("selection")); assertEquals(emptyList<Any>(),c.writes("selection"))
        assertEquals(3,twinkly.devicesFor(Twinkly.selectionValue(listOf("forgotten-light"))).size)
        assertEquals(3,twinkly.devicesFor(null).size)
        assertEquals(listOf("Fixture A","Fixture C"),twinkly.devicesFor("""["aa:00:00:00:00:0c","aa:00:00:00:00:0a"]""").map { it.name })
    }

    @Test fun movieEffectsPlayOnlyOnLightsThatHaveThem() {
        save()
        runBlocking { fakes.forEach { light(it).fetchEffects() } }
        b.mode="off"
        step("effect-movie")
        run("Effect",mapOf(Twinkly.EFFECT to "movie:M2",Twinkly.EFFECT_TITLE to "Snow"))
        assertEquals(listOf("movies/current" to mapOf("id" to 1),mode("movie")),a.writes("effect-movie"))
        assertEquals(1,a.currentMovie)
        // A light without that movie re-reads its movies and is left alone.
        assertEquals(emptyList<Any>(),b.writes("effect-movie"))
        assertTrue("movies" in b.requests("effect-movie"))
        assertEquals("off",b.mode)
        assertEquals("Snow",Twinkly.effectTitle(mapOf(Twinkly.EFFECT to "movie:M2",Twinkly.EFFECT_TITLE to "Snow"),false))
        // None of the lights has it: say so.
        val failure=runCatching { run("Effect",mapOf(Twinkly.EFFECT to "movie:M7",Twinkly.EFFECT_TITLE to "Gone")) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("don't have that effect"))
    }

    @Test fun doubleTapPlaysTheSecondEffectAndBuiltInEffectsSelectThenSwitchMode() {
        save()
        runBlocking { fakes.forEach { light(it).fetchEffects() } }
        step("effect-builtin")
        val options=mapOf(Twinkly.EFFECT to "movie:M2",Twinkly.DOUBLE_EFFECT to "effect:3",Twinkly.DOUBLE_EFFECT_TITLE to "")
        run("Effect",options,doubleTap=true)
        assertEquals(listOf("led/effects/current" to mapOf("effect_id" to 3),mode("effect")),b.writes("effect-builtin"))
        assertEquals(listOf("effect","effect","effect"),fakes.map { it.mode })
        assertEquals(3,a.currentEffect)
        assertEquals("Built-in effect 4",Twinkly.effectTitle(options,true))
        assertEquals("Built-in effect 4",Twinkly.doubleTitle(Binding("Twinkly","TTModeTwinklyEffect",options)))
        assertEquals("Effect 2",Twinkly.doubleTitle(Binding("Twinkly","TTModeTwinklyEffect")))
        assertEquals("Sleep fast",Twinkly.doubleTitle(Binding("Twinkly","TTModeTwinklySleep")))
        assertEquals("effect",light(a).lastOnMode)
    }

    @Test fun anEffectButtonWithNothingChosenPlaysTheFirstOrSecondEffect() {
        save()
        runBlocking { fakes.forEach { light(it).fetchEffects() } }
        step("effect-default")
        run("Effect")
        assertEquals(0,a.currentMovie); assertEquals("movie",a.mode)
        assertEquals(listOf("movies/current" to mapOf("id" to 0),mode("movie")),b.writes("effect-default"))
        assertEquals(emptyList<Any>(),c.writes("effect-default"))
        step("effect-default-double")
        run("Effect",doubleTap=true)
        assertEquals(1,a.currentMovie)
        assertEquals(emptyList<Any>(),b.writes("effect-default-double"))
    }

    @Test fun dimmingPastTheLowestStepTurnsOffAndLoweringAnOffLightWritesNothing() {
        save(a)
        a.brightness=10
        step("dim-to-off")
        run("LowerBrightness")
        assertEquals(listOf(off()),a.writes("dim-to-off"))
        assertEquals(10,a.brightness)
        step("lower-while-off")
        run("LowerBrightness"); run("LowerBrightness",doubleTap=true)
        assertEquals(emptyList<Any>(),a.writes("lower-while-off"))
        assertEquals("off",a.mode)
        step("on-after-dim")
        run("TurnOn")
        assertEquals(listOf(mode("movie")),a.writes("on-after-dim"))
        assertEquals(10,a.brightness)
    }

    @Test fun raisingAnOffLightTurnsItOnWithItsEffectAndDoubleTapStepsTwice() {
        save(c)
        c.brightness=50
        step("raise-from-off")
        run("RaiseBrightness")
        assertEquals(listOf(brightness(60),mode("movie"),mode("effect")),c.writes("raise-from-off"))
        assertEquals("effect",c.mode)
        step("raise-double")
        run("RaiseBrightness",doubleTap=true)
        assertEquals(listOf(brightness(80)),c.writes("raise-double"))
        step("raise-max")
        run("RaiseBrightness",doubleTap=true); run("RaiseBrightness")
        assertEquals(listOf(brightness(100),brightness(100)),c.writes("raise-max"))
        step("lower-double")
        run("LowerBrightness",doubleTap=true)
        assertEquals(listOf(brightness(80)),c.writes("lower-double"))
    }

    @Test fun sleepFadesOutThenTurnsOffAtFullBrightnessForNextTime() {
        save(a)
        a.brightness=20
        step("fade")
        run("Sleep",mapOf(Twinkly.DURATION to "2"))
        awaitFade(light(a))
        awaitLastWrite(a,"fade",fullBrightness())
        Thread.sleep(600)
        val fade=a.writes("fade")
        val values=fade.filter { it.first=="led/out/brightness" && it.second!!.containsKey("value") }.map { it.second!!["value"] as Int }
        assertTrue("$fade",values.size>=6 && values==values.sortedDescending() && values.min()>=5)
        // Nothing after turning off but removing dimming, which keeps the light off.
        assertEquals(listOf(off(),fullBrightness()),fade.takeLast(2))
        assertEquals(listOf("off",false),listOf(a.mode,a.brightnessEnabled))
        assertEquals(-1,light(a).restoreBrightness)
        assertFalse(storage.value!!.contains("restoreBrightness"))
        step("on-after-sleep")
        run("TurnOn")
        assertEquals(listOf(mode("movie")),a.writes("on-after-sleep"))
        assertEquals(listOf("movie",false),listOf(a.mode,a.brightnessEnabled))
    }

    @Test fun anEffectASleepingLightLacksLeavesItOff() {
        save(a,b)
        runBlocking { light(b).fetchEffects() }
        b.mode="movie"; b.brightness=30; b.brightnessEnabled=true
        step("sleep-b")
        runBlocking { light(b).sleep(1) }; awaitFade(light(b)); awaitLastWrite(b,"sleep-b",fullBrightness())
        step("effect-missing-after-sleep")
        run("Effect",mapOf(Twinkly.EFFECT to "movie:M2",Twinkly.EFFECT_TITLE to "Snow"))
        assertEquals(emptyList<Any>(),b.writes("effect-missing-after-sleep"))
        assertEquals("off",b.mode)
        // A built-in effect the light doesn't list is also refused before anything is written.
        step("builtin-missing")
        b.effects=2
        runBlocking { light(b).fetchEffects() }
        runCatching { runBlocking { light(b).playEffect(TwinklyEffect("effect:4","")) } }
        assertEquals(emptyList<Any>(),b.writes("builtin-missing"))
        assertEquals("off",b.mode)
    }

    @Test fun turningOffDuringSleepFinishesItAtFullBrightness() {
        save(a)
        a.brightness=40
        step("off-during-sleep")
        run("Sleep",mapOf(Twinkly.DURATION to "4"))
        Thread.sleep(1200)
        run("TurnOff")
        Thread.sleep(800)
        val writes=a.writes("off-during-sleep")
        assertEquals("$writes",listOf(off(),fullBrightness()),writes.takeLast(2))
        assertEquals(listOf("off",false),listOf(a.mode,a.brightnessEnabled))
        assertFalse(light(a).fading)
        assertEquals(-1,light(a).restoreBrightness)
        // Turning off without a Sleep leaves dimming alone.
        a.mode="movie"; a.brightnessEnabled=true; a.brightness=40
        step("plain-off")
        run("TurnOff")
        assertEquals(listOf(off()),a.writes("plain-off"))
    }

    @Test fun turningOnDuringSleepCancelsTheFadeAndRestoresBrightness() {
        save(a)
        a.brightness=40
        step("fade-interrupted")
        run("Sleep",mapOf(Twinkly.DURATION to "4"))
        Thread.sleep(1200)
        run("TurnOn")
        Thread.sleep(800)
        val writes=a.writes("fade-interrupted")
        assertEquals("$writes",listOf(brightness(40),mode("movie")),writes.takeLast(2))
        assertEquals(listOf("movie",40),listOf(a.mode,a.brightness))
        assertFalse(light(a).fading)
        assertEquals(-1,light(a).restoreBrightness)
    }

    @Test fun turningOnWhileSleepReadsTheLightsStateStopsTheSleep() {
        save(a)
        a.brightness=50
        step("sleep-then-on")
        val arrived=java.util.concurrent.CountDownLatch(1)
        a.holdModeRead=arrived
        runBlocking {
            // Sleep waits on the light's state while Turn on arrives.
            val sleeping=launch(Dispatchers.IO) { light(a).sleep(2) }
            assertTrue(arrived.await(5,java.util.concurrent.TimeUnit.SECONDS))
            val turningOn=launch(Dispatchers.IO) { light(a).turnOn() }
            Thread.sleep(200)
            a.releaseModeRead.countDown()
            sleeping.join(); turningOn.join()
        }
        Thread.sleep(1000)
        assertFalse(light(a).fading)
        val writes=a.writes("sleep-then-on")
        assertTrue("$writes",writes.none { it.first=="led/out/brightness" })
        assertEquals(listOf("movie",50),listOf(a.mode,a.brightness))
    }

    @Test fun sleepingAgainMidFadeTurnsOffAtFullBrightness() {
        save(a)
        a.brightness=60
        step("fade-restarted")
        run("Sleep",mapOf(Twinkly.DURATION to "4"))
        Thread.sleep(1200)
        run("Sleep",mapOf(Twinkly.DURATION to "0"))
        Thread.sleep(600)
        assertEquals(listOf("off",false),listOf(a.mode,a.brightnessEnabled))
        assertEquals(listOf(off(),fullBrightness()),a.writes("fade-restarted").takeLast(2))
        run("TurnOn")
        assertEquals(listOf(off(),fullBrightness(),mode("movie")),a.writes("fade-restarted").takeLast(3))
    }

    @Test fun immediateSleepTurnsOffAtFullBrightnessAndSleepFastDefaultsToTwoSeconds() {
        save(a)
        step("sleep-immediate")
        run("Sleep",mapOf(Twinkly.DURATION to "0"))
        assertEquals(listOf(off(),fullBrightness()),a.writes("sleep-immediate"))
        a.mode="movie"; a.brightness=4; a.brightnessEnabled=true
        step("sleep-dim")
        run("Sleep",mapOf(Twinkly.DURATION to "30"))
        assertEquals(listOf(off(),fullBrightness()),a.writes("sleep-dim"))
        a.mode="movie"; a.brightness=20; a.brightnessEnabled=true
        step("sleep-fast")
        val started=System.currentTimeMillis()
        run("Sleep",mapOf(Twinkly.DURATION to "60"),doubleTap=true)
        awaitFade(light(a))
        awaitLastWrite(a,"sleep-fast",fullBrightness())
        assertTrue(System.currentTimeMillis()-started in 1500..5000)
        assertEquals(off(),a.writes("sleep-fast").dropLast(1).last())
        assertEquals(listOf("Immediate","1 second","30 seconds","1 minute","2 minutes"),listOf(0,1,30,90,120).map { Twinkly.durationText(it) })
    }

    @Test fun nextEffectStepsThroughTheSharedEffectsAndDoubleTapGoesBack() {
        save()
        runBlocking { fakes.forEach { light(it).fetchEffects() } }
        val onlyA=mapOf(Twinkly.DEVICES to Twinkly.selectionValue(listOf("aa:00:00:00:00:0a")))
        step("next-effect")
        a.currentMovie=0
        run("NextEffect",onlyA)
        assertEquals(listOf("movie",1),listOf(a.mode,a.currentMovie))
        // After the movies come the built-in effects.
        run("NextEffect",onlyA)
        assertEquals(listOf("effect",0),listOf(a.mode,a.currentEffect))
        run("NextEffect",onlyA,doubleTap=true)
        assertEquals(listOf("movie",1),listOf(a.mode,a.currentMovie))
        // It wraps from the last effect to the first.
        a.mode="effect"; a.currentEffect=4
        run("NextEffect",onlyA)
        assertEquals(listOf("movie",0),listOf(a.mode,a.currentMovie))
        assertEquals(emptyList<Any>(),b.writes("next-effect")); assertEquals(emptyList<Any>(),c.writes("next-effect"))
        assertEquals("Previous effect",Twinkly.doubleTitle(Binding("Twinkly","TTModeTwinklyNextEffect")))
        // With every light off there is no current effect: next is the first, previous the last.
        a.mode="off"
        step("next-from-off")
        run("NextEffect",onlyA,doubleTap=true)
        assertEquals(listOf("effect",4),listOf(a.mode,a.currentEffect))
    }

    @Test fun twinklyGroupsAreNamedAfterTheirLightsAndCanOnlyBeRenamed() = runBlocking {
        save()
        a.group="G1" to "master"; b.group="G1" to "slave"; c.group="G2" to "master"
        step("groups")
        fakes.forEach { light(it).fetchDetails() }
        assertTrue("summary" in a.requests("groups"))
        // A Twinkly group needs two saved lights; C's group has only itself.
        assertEquals(listOf(TwinklyGroup("twinkly:G1","Fixture A + Fixture B",listOf("aa:00:00:00:00:0a","aa:00:00:00:00:0b"))),twinkly.groups)
        assertEquals("twinkly:G1",JSONArray(storage.value).getJSONObject(0).getString("group"))
        twinkly.saveGroup("Porch",emptyList(),"twinkly:G1")
        assertEquals("Porch",twinkly.groups.single().name)
        assertEquals("Porch",Twinkly(storage).groups.single().name)
        twinkly.deleteGroup(twinkly.groups.single())
        assertEquals("a Twinkly group stays until it is changed in the Twinkly app",1,twinkly.groups.size)
        twinkly.saveGroup("  ",emptyList(),"twinkly:G1")
        assertEquals("Fixture A + Fixture B",twinkly.groups.single().name)
        // "Twinkly Haight Left" reads as "Haight Left" in a group name.
        twinkly.merge(listOf(TwinklyFound("aa:00:00:00:00:0a",a.address,"Twinkly Haight Left",null,100)))
        assertEquals("Fixture B + Haight Left",twinkly.groups.single().name)
        // Leaving the Twinkly group in its app removes it here.
        b.group=null; light(b).fetchDetails()
        assertEquals(emptyList<TwinklyGroup>(),twinkly.groups)
        assertEquals(listOf(emptyList<Any>(),emptyList(),emptyList()),fakes.map { it.writes("groups") })
    }

    @Test fun customGroupsCombineWithLightsAndControlOnlyTheirLights() {
        save()
        runBlocking { a.group="G1" to "master"; b.group="G1" to "slave"; fakes.forEach { light(it).fetchDetails() } }
        val corner=twinkly.saveGroup("Corner",listOf("aa:00:00:00:00:0a","aa:00:00:00:00:0c"))
        assertTrue(corner.startsWith("group:"))
        assertEquals(listOf("twinkly:G1",corner),twinkly.groups.map { it.id })
        assertEquals(listOf("Corner"),Twinkly(storage).groups.filter { it.custom }.map { it.name })
        val unnamed=twinkly.saveGroup("",listOf("aa:00:00:00:00:0b"))
        assertEquals("Group",twinkly.groups.first { it.id==unnamed }.name)
        assertTrue(runCatching { twinkly.saveGroup("Empty",emptyList()) }.isFailure)
        // A selection is the union of its lights and its groups' lights.
        assertEquals(listOf("Fixture A","Fixture B","Fixture C"),twinkly.devicesFor(Twinkly.selectionValue(listOf("twinkly:G1","aa:00:00:00:00:0c"))).map { it.name })
        a.mode="off"
        step("group-action")
        run("TurnOn",mapOf(Twinkly.DEVICES to Twinkly.selectionValue(listOf(corner))))
        assertEquals(listOf("movie","off","effect"),fakes.map { it.mode })
        assertEquals(emptyList<Any>(),b.writes("group-action"))
        twinkly.deleteGroup(twinkly.groups.first { it.id==corner })
        assertEquals(listOf("twinkly:G1"),twinkly.groups.map { it.id }.filter { it==corner || it.startsWith("twinkly:") })
        assertFalse(storage.values["groups"]!!.contains(corner))
        // A deleted group's selection matches nothing, so the action controls every light again.
        assertEquals(3,twinkly.devicesFor(Twinkly.selectionValue(listOf(corner))).size)
    }

    @Test fun checklistNarrowsToAGroupKeepsALightAndSavesNothingForEveryLight() = runBlocking {
        save()
        a.group="G1" to "master"; b.group="G1" to "slave"
        fakes.forEach { light(it).fetchDetails() }
        val (lightA,lightB,lightC)=listOf("aa:00:00:00:00:0a","aa:00:00:00:00:0b","aa:00:00:00:00:0c")
        // From every light, ticking a group narrows to just that group.
        val group=twinkly.toggleSelection(null,"twinkly:G1",true)
        assertEquals(listOf("twinkly:G1"),Twinkly.selectionIds(group))
        assertEquals(listOf(lightA,lightB),twinkly.devicesFor(group).map { it.id })
        // From every light, unticking a light starts from all the others.
        assertEquals(listOf(lightA,lightC),Twinkly.selectionIds(twinkly.toggleSelection(null,lightB,false)))
        // Ticking the remaining light with the group selected keeps both.
        val withC=twinkly.toggleSelection(group,lightC,true)
        assertEquals(listOf("twinkly:G1",lightC),Twinkly.selectionIds(withC))
        // Every light and no group saves nothing.
        assertNull(twinkly.toggleSelection(Twinkly.selectionValue(listOf(lightA,lightB)),lightC,true))
        // A selection that would match no light is refused.
        val onlyC=Twinkly.selectionValue(listOf(lightC))
        assertEquals(onlyC,twinkly.toggleSelection(onlyC,lightC,false))
        assertEquals(group,twinkly.toggleSelection(group,"twinkly:G1",false))
        assertNull(twinkly.toggleSelection(null,lightC,true))
        assertEquals(listOf(lightA,lightB,lightC),twinkly.savedSelection(withC)?.let { twinkly.devicesMatching(it).map { it.id } })
        assertNull(twinkly.savedSelection(Twinkly.selectionValue(listOf("forgotten-light"))))
    }

    @Test fun groupStatusCountsLightsAndSaysHowManyAreOn() = runBlocking {
        save()
        val all=listOf(light(a),light(b),light(c))
        assertEquals("Lights: 0",twinklyGroupStatus(emptyList()))
        all.forEach { it.refreshState() }
        assertEquals("Lights: 3 · Partly on",twinklyGroupStatus(all))
        assertEquals("Lights: 2 · Off",twinklyGroupStatus(listOf(light(b),light(c))))
        assertEquals("Lights: 1 · On",twinklyGroupStatus(listOf(light(a))))
    }

    @Test fun actionsWithoutSavedLightsExplainHowToFindThem() {
        val failure=runCatching { run("Toggle") }.exceptionOrNull()
        assertTrue(failure is TwinklyException)
        assertEquals(Twinkly.State.NotConnected,twinkly.state)
    }

    @Test fun broadcastSendsDiscoverAndCollectsLightsThatAnswerOk() {
        DatagramSocket(0,InetAddress.getByName("127.0.0.1")).use { fake ->
            fake.soTimeout=3000
            val received=mutableListOf<ByteArray>()
            val responder=thread {
                val packet=DatagramPacket(ByteArray(64),64)
                fake.receive(packet)
                received+=packet.data.copyOf(packet.length)
                fun send(bytes: ByteArray) = fake.send(DatagramPacket(bytes,bytes.size,packet.socketAddress))
                send("nope".toByteArray())
                send(byteArrayOf(127,0,0,1)+"OKTwinkly_ABCDEF".toByteArray()+byteArrayOf(0))
            }
            val discovery=TwinklyDiscovery(null,port=fake.localPort,listenMillis=1500)
            val answered=discovery.broadcast(listOf(InetAddress.getByName("127.0.0.1")))
            responder.join()
            assertEquals(listOf("127.0.0.1"),answered)
            assertArrayEquals(byteArrayOf(1)+"discover".toByteArray(),received.single())
        }
    }

    @Test fun withoutBroadcastRepliesDiscoverySweepsTheSubnetAndProbesSavedAddresses() = runBlocking {
        val swept=mutableListOf<String>()
        val discovery=object: TwinklyDiscovery(null,listenMillis=300) {
            override fun broadcastTargets()=emptyList<InetAddress>()
            override fun sweepAddresses()=listOf(a.address,b.address,c.address,"127.0.0.1:1").also { swept+=it }
        }
        step("sweep")
        val found=discovery.discover(listOf(a.address))
        assertEquals(setOf("Fixture A","Fixture B","Fixture C"),found.map { it.name }.toSet())
        assertEquals(4,swept.size)
        assertEquals("saved address is probed once",listOf("gestalt"),a.requests("sweep"))
        assertTrue(fakes.all { it.writes("sweep").isEmpty() && "login" !in it.requests("sweep") })
    }
}
