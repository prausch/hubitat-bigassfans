/*
    Big Ass Fans i6 (local)

    Local control of Big Ass Fans ceiling fans that run firmware 3.x (Haiku, i6, es6).
    Talks to the fan directly on TCP 31415: protobuf in SLIP frames, no cloud, no account.

    Copyright (c) 2026 Paul Rauschelbach. MIT License, see LICENSE.
    https://github.com/prausch/hubitat-bigassfans

    Protocol references (field numbers and framing):
      https://github.com/jfroy/aiobafi6
      https://github.com/ST-SmartHome/smartthings-drivers (bigassfans-driver)

    One connection is held open. The fan pushes changes made by the remote or its app, but a
    push can omit the speed, so state is re-read after every command and every pushed change.
    A slow poll covers anything missed.

    Not affiliated with or endorsed by Big Ass Fans.
*/

import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

@Field static final String VERSION = "0.9.0"
@Field static final int PORT = 31415

// Properties field numbers
@Field static final int F_MODEL = 2
@Field static final int F_FIRMWARE = 7
@Field static final int F_CAPABILITIES = 17
@Field static final int F_MODE = 43
@Field static final int F_REVERSE = 44
@Field static final int F_SPEED = 46
@Field static final int F_WHOOSH = 58
@Field static final int F_RPM = 64
@Field static final int F_ECO = 65
@Field static final int F_LIGHT_MODE = 68
@Field static final int F_LIGHT_PCT = 69
@Field static final int F_TEMP = 86

// Sub-fields of F_CAPABILITIES. An uplight-only fan sets just the second.
@Field static final int CAP_LIGHT = 4
@Field static final int CAP_UPLIGHT = 6

@Field static final int MODE_OFF = 0
@Field static final int MODE_ON = 1
@Field static final int MODE_AUTO = 2

// Query categories
@Field static final int Q_ALL = 0
@Field static final int Q_FAN = 1
@Field static final int Q_LIGHT = 2

// Hubitat has five named speeds, the fan has seven.
@Field static final Map<String, Integer> NAMED = [
    "low": 1, "medium-low": 2, "medium": 4, "medium-high": 6, "high": 7,
]
@Field static final List<String> NAME_OF = [
    "off", "low", "medium-low", "medium-low", "medium", "medium-high", "medium-high", "high",
]

// Per-device scratch data (receive buffer, link timestamps). In memory only:
// `state` is written to the hub's database on every change.
@Field static final ConcurrentHashMap<String, Map> MEM = new ConcurrentHashMap<String, Map>()

metadata {
    // singleThreaded: parse() must not run twice at once over the same buffer
    definition(name: "Big Ass Fans i6 (local)", namespace: "prausch",
               author: "Paul Rauschelbach", singleThreaded: true,
               importUrl: "https://raw.githubusercontent.com/prausch/hubitat-bigassfans/main/bigassfans-i6.groovy") {
        capability "Actuator"
        capability "FanControl"
        capability "Switch"
        capability "SwitchLevel"
        capability "Initialize"
        capability "Refresh"

        attribute "fanSpeed", "number"          // 0-7, as the fan reports it
        attribute "mode", "enum", ["off", "on", "auto"]
        attribute "direction", "enum", ["forward", "reverse"]
        attribute "whoosh", "enum", ["on", "off"]
        attribute "eco", "enum", ["on", "off"]
        attribute "rpm", "number"
        // An attribute, not the TemperatureMeasurement capability, so the fan
        // is not offered to HomeKit or room averages as a temperature sensor.
        attribute "temperature", "number"
        attribute "connection", "enum", ["ok", "down"]

        command "auto"
        command "setFanSpeed", [[name: "Speed*", type: "NUMBER", description: "0 (off) to 7"]]
        command "setDirection", [[name: "Direction*", type: "ENUM", constraints: ["forward", "reverse"],
                                  description: "Stops the fan first and leaves it off"]]
        command "setWhoosh", [[name: "Whoosh*", type: "ENUM", constraints: ["on", "off"]]]
        command "setEco", [[name: "Eco*", type: "ENUM", constraints: ["on", "off"]]]
    }
    preferences {
        input(name: "ip", type: "string", title: "Fan IP address", required: true)
        input(name: "pollMinutes", type: "enum", title: "Backup poll interval (minutes)",
              options: ["1", "5", "10", "15"], defaultValue: "5")
        input(name: "lightChild", type: "bool", title: "Create a light device if the fan reports a light",
              defaultValue: true)
        input(name: "txtEnable", type: "bool", title: "Log changes", defaultValue: true)
        input(name: "logEnable", type: "bool", title: "Debug logging (off after 30 min)", defaultValue: false)
    }
}

// ---- lifecycle -------------------------------------------------------------

void installed() {
    sendEvent(name: "supportedFanSpeeds",
              value: groovy.json.JsonOutput.toJson(["low", "medium-low", "medium", "medium-high", "high",
                                                   "on", "off", "auto"]))
}

void updated() {
    if (logEnable) runIn(1800, "logsOff")
    initialize()
}

void uninstalled() {
    unschedule()
    closeSocket()
    MEM.remove(device.id.toString())
}

void logsOff() { device.updateSetting("logEnable", [value: "false", type: "bool"]) }

// Also runs at hub start-up.
void initialize() {
    unschedule("poll")
    unschedule("linkTimeout")
    unschedule("connect")
    if (!ip) {
        log.warn "${device.displayName}: set the fan's IP address"
        return
    }
    installed()
    updateDataValue("driverVersion", VERSION)
    mem().backoff = 0
    String every = pollMinutes ?: "5"
    int offset = (device.id as Long) % 60
    schedule(every == "1" ? "${offset} * * * * ?" : "${offset} */${every} * * * ?", "poll")
    connect()
}

// ---- connection ------------------------------------------------------------

private Map mem() {
    String id = device.id.toString()
    Map m = MEM.get(id)
    if (m == null) {
        m = [buf: "", rx: 0L, tx: 0L, openedAt: 0L, retryAt: 0L, backoff: 0, pending: null]
        MEM.put(id, m)
    }
    return m
}

private void closeSocket() {
    try {
        interfaces.rawSocket.close()
    } catch (e) {
        debug "close: ${e.message}"
    }
}

void connect() {
    closeSocket()
    Map m = mem()
    m.buf = ""
    m.openedAt = now()
    m.retryAt = 0L
    m.tx = m.rx   // nothing outstanding on the new connection
    try {
        interfaces.rawSocket.connect(ip.trim(), PORT, byteInterface: true, readDelay: 100, keepAlive: true)
        debug "connected to ${ip}"
        query(Q_ALL)
    } catch (e) {
        debug "connect failed: ${e.message}"
        linkDown()
    }
}

// Reports errors and disconnections, including for the old socket that connect()
// has just closed. Right after connecting, test the link instead of dropping it.
void socketStatus(String message) {
    debug "socketStatus: ${message}"
    if (now() - (mem().openedAt as Long) < 2000) runIn(3, "poll")
    else linkDown()
}

void poll() { query(Q_ALL) }

void queryFan() { query(Q_FAN) }

void queryLight() { query(Q_LIGHT) }

void refresh() { query(Q_ALL) }

private void query(int category) {
    try {
        interfaces.rawSocket.sendMessage(frame(msg(2, msg(3, vint(1, category)))))
        Map m = mem()
        // Time out from the first unanswered query. Restarting the clock on
        // every query would keep a dead link looking alive.
        if ((m.tx as Long) <= (m.rx as Long)) {
            m.tx = now()
            runIn(8, "linkTimeout")
        }
    } catch (e) {
        debug "query failed: ${e.message}"
        linkDown()
    }
}

void linkTimeout() {
    Map m = mem()
    if ((m.rx as Long) < (m.tx as Long)) linkDown()
}

private void linkDown() {
    Map m = mem()
    if (current("connection") != "down") {
        log.warn "${device.displayName}: no reply from ${ip}, reconnecting"
        sendEvent(name: "connection", value: "down")
    }
    if ((m.retryAt as Long) > now()) return   // a retry is already on its way
    // 1 s, then 5 s doubling to 5 min, so an unplugged fan doesn't keep the hub busy
    int tries = m.backoff as int
    int wait = tries == 0 ? 1 : Math.min(300, 5 * (1 << Math.min(6, tries - 1)))
    m.backoff = tries + 1
    m.retryAt = now() + wait * 1000L
    runIn(wait, "connect")
}

// ---- commands --------------------------------------------------------------

void on() { setFanSpeed(state.lastSpeed ?: 3) }

void off() { commit([(F_MODE): MODE_OFF]) }

void auto() { commit([(F_MODE): MODE_AUTO]) }

void setFanSpeed(speed) {
    int s = Math.max(0, Math.min(7, speed as int))
    if (s == 0) off()
    else commit([(F_MODE): MODE_ON, (F_SPEED): s])
}

void setLevel(level, duration = null) {
    int pct = Math.max(0, Math.min(100, level as int))
    setFanSpeed(Math.ceil(pct * 7 / 100) as int)
}

void setSpeed(String speed) {
    if (speed == "off") off()
    else if (speed == "on") on()
    else if (speed == "auto") auto()
    else if (NAMED.containsKey(speed)) setFanSpeed(NAMED[speed])
    else log.warn "${device.displayName}: unknown speed '${speed}'"
}

void cycleSpeed() {
    List<Integer> steps = [0] + (NAMED.values() as List)
    int cur = current("mode") == "on" ? (current("fanSpeed") ?: 0) as int : 0
    setFanSpeed(steps.find { it > cur } ?: 0)
}

void setWhoosh(String value) { commit([(F_WHOOSH): value == "on" ? 1 : 0]) }

void setEco(String value) { commit([(F_ECO): value == "on" ? 1 : 0]) }

// The motor must not be reversed at speed: stop, wait for it, then commit.
void setDirection(String direction) {
    unschedule("applyDirection")
    state.wantReverse = direction == "reverse"
    state.directionTries = 0
    if (current("mode") != "off") off()
    queryFan()
    runIn(5, "applyDirection")
}

void applyDirection() {
    if (state.wantReverse == null) return
    // Only a reading from the last few seconds proves the motor has stopped.
    boolean stopped = now() - ((mem().rpmAt ?: 0L) as Long) < 8000 && (current("rpm") as Integer) == 0
    if (stopped && current("mode") == "off") {
        commit([(F_REVERSE): state.wantReverse ? 1 : 0])
        state.remove("wantReverse")
    } else if ((state.directionTries as int) < 24) {   // 2 min to spin down
        state.directionTries = (state.directionTries as int) + 1
        queryFan()
        runIn(5, "applyDirection")
    } else {
        log.warn "${device.displayName}: the fan did not stop, direction left unchanged"
        state.remove("wantReverse")
    }
}

// ---- light (child device, "Generic Component Dimmer") ----------------------

void componentOn(child) { commit([(F_LIGHT_MODE): MODE_ON]) }

void componentOff(child) { commit([(F_LIGHT_MODE): MODE_OFF]) }

void componentSetLevel(child, level, duration = null) {
    int pct = Math.max(0, Math.min(100, level as int))
    if (pct == 0) componentOff(child)
    else commit([(F_LIGHT_MODE): MODE_ON, (F_LIGHT_PCT): pct])
}

// The fan has no gradual dimming, so step once per call.
void componentStartLevelChange(child, direction) {
    int now = (child.currentValue("level") ?: 0) as int
    componentSetLevel(child, direction == "up" ? now + 10 : Math.max(1, now - 10))
}

void componentStopLevelChange(child) { }

void componentRefresh(child) { queryLight() }

private lightDevice() { return getChildDevice("${device.deviceNetworkId}-light") }

private void createLight() {
    if (lightChild == false || lightDevice()) return
    try {
        // isComponent: false lets the light be renamed and shared to HomeKit by itself
        addChildDevice("hubitat", "Generic Component Dimmer", "${device.deviceNetworkId}-light",
                       [name: "Big Ass Fans light", label: "${device.displayName} Light", isComponent: false])
        log.info "${device.displayName}: created a light device"
        runIn(1, "queryLight")
    } catch (e) {
        log.warn "${device.displayName}: could not create the light device: ${e.message}"
    }
}

private void applyLight(Map<Integer, Object> p) {
    def light = lightDevice()
    if (!light) return
    int level = p[F_LIGHT_PCT] != null ? p[F_LIGHT_PCT] as int : (light.currentValue("level", true) ?: 0) as int
    List<Map> events = []
    if (p[F_LIGHT_MODE] != null) {
        int mode = p[F_LIGHT_MODE] as int
        // In Auto the fan decides, and reports 0% while the light is off.
        boolean lit = mode == MODE_ON || (mode == MODE_AUTO && level > 0)
        events << [name: "switch", value: lit ? "on" : "off"]
        if (p[F_LIGHT_PCT] == null) runIn(1, "queryLight")   // push without a level
    }
    // Keep the last level while off, as Hubitat dimmers do.
    if (p[F_LIGHT_PCT] != null && level > 0) events << [name: "level", value: level, unit: "%"]
    events = events.findAll { light.currentValue(it.name, true)?.toString() != it.value.toString() }
    events.each { it.descriptionText = "${light.displayName} ${it.name} is ${it.value}${it.unit ?: ''}" }
    if (events) light.parse(events)
}

private void commit(Map<Integer, Integer> props) {
    mem().pending = [props: props, at: now(), resent: false]
    transmit(props)
}

private void transmit(Map<Integer, Integer> props) {
    // Ascending field order matters: the fan silently ignores a speed that
    // comes before the mode.
    String body = props.keySet().sort().collect { vint(it as int, props[it] as int) }.join("")
    try {
        interfaces.rawSocket.sendMessage(frame(msg(2, msg(2, msg(3, body)))))
    } catch (e) {
        debug "send failed: ${e.message}"
    }
    if (props.keySet().any { it != F_LIGHT_MODE && it != F_LIGHT_PCT }) runIn(1, "queryFan")
    else runIn(1, "queryLight")
}

// ---- receiving -------------------------------------------------------------

void parse(String hex) {
    Map m = mem()
    String buf = (m.buf as String) + hex.toUpperCase()
    int start = 0
    // Frames end with C0. Step by whole bytes: "0C 0x" also contains "C0".
    for (int i = 0; i + 2 <= buf.length(); i += 2) {
        if (buf.substring(i, i + 2) == "C0") {
            if (i > start) handleFrame(buf.substring(start, i))
            start = i + 2
        }
    }
    String rest = buf.substring(start)
    m.buf = rest.length() > 16384 ? "" : rest
}

private void handleFrame(String hex) {
    Map<Integer, Object> props = [:]
    try {
        fields(unescape(hex)).findAll { it[0] == 2 }.each { root ->
            fields(root[1] as List).findAll { it[0] == 4 }.each { result ->
                fields(result[1] as List).findAll { it[0] == 2 }.each { p ->
                    fields(p[1] as List).each { props[it[0] as int] = it[1] }
                }
            }
        }
    } catch (e) {
        debug "unreadable frame (${hex.length() / 2} bytes): ${e.message}"
        return
    }
    Map m = mem()
    m.rx = now()
    m.backoff = 0
    if (current("connection") != "ok") {
        sendEvent(name: "connection", value: "ok")
        log.info "${device.displayName}: connected"
        Map p = m.pending as Map
        // A command sent into a dead connection gets one more try, if recent.
        if (p && !p.resent && now() - (p.at as Long) < 30000) {
            p.resent = true
            transmit(p.props as Map)
        }
    } else {
        m.pending = null   // the link was up after the last command, so it got through
    }
    if (props) apply(props)
}

private void apply(Map<Integer, Object> p) {
    if (p[F_MODEL] instanceof List) updateDataValue("model", text(p[F_MODEL]))
    if (p[F_FIRMWARE] instanceof List) updateDataValue("firmware", text(p[F_FIRMWARE]))

    if (p[F_CAPABILITIES] instanceof List) {
        List caps = fields(p[F_CAPABILITIES] as List).findAll { it[1] == 1L }.collect { it[0] as int }
        if (caps.contains(CAP_LIGHT) || caps.contains(CAP_UPLIGHT)) createLight()
    }
    if (p[F_LIGHT_MODE] != null || p[F_LIGHT_PCT] != null) applyLight(p)

    boolean hasMode = p[F_MODE] != null
    boolean hasSpeed = p[F_SPEED] != null
    String oldMode = current("mode")
    int mode = hasMode ? p[F_MODE] as int : ["off", "on", "auto"].indexOf(oldMode ?: "off")
    int speed = hasSpeed ? p[F_SPEED] as int : (current("fanSpeed") ?: 0) as int

    if (hasMode) {
        String name = ["off", "on", "auto"][mode]
        change("mode", name)
        change("switch", mode == MODE_OFF ? "off" : "on")
        if (!hasSpeed && name != oldMode) runIn(1, "queryFan")   // push without a speed
    }
    if (hasSpeed) {
        change("fanSpeed", speed)
        change("level", Math.round(speed * 100 / 7) as int, "%")
        if (mode == MODE_ON && speed > 0 && state.lastSpeed != speed) state.lastSpeed = speed
    }
    if (hasMode || hasSpeed) change("speed", mode == MODE_AUTO ? "auto" : NAME_OF[mode == MODE_OFF ? 0 : speed])
    if (p[F_REVERSE] != null) change("direction", p[F_REVERSE] as int ? "reverse" : "forward")
    if (p[F_WHOOSH] != null) change("whoosh", p[F_WHOOSH] as int ? "on" : "off")
    if (p[F_ECO] != null) change("eco", p[F_ECO] as int ? "on" : "off")
    if (p[F_RPM] != null) {
        mem().rpmAt = now()
        sendEvent(name: "rpm", value: p[F_RPM] as int, unit: "rpm")
    }
    if (p[F_TEMP] != null) {
        BigDecimal c = (p[F_TEMP] as BigDecimal) / 100
        BigDecimal t = location.temperatureScale == "F" ? c * 9 / 5 + 32 : c
        sendEvent(name: "temperature", value: t.setScale(1, BigDecimal.ROUND_HALF_UP),
                  unit: "°${location.temperatureScale}")
    }
}

// Skips Hubitat's cache: it holds values from the start of the running method,
// and one parse() can carry several frames.
private current(String name) { return device.currentValue(name, true) }

private void change(String name, value, String unit = null) {
    if (current(name)?.toString() == value.toString()) return
    String text = "${device.displayName} ${name} is ${value}${unit ?: ''}"
    if (txtEnable) log.info text
    sendEvent(name: name, value: value, unit: unit, descriptionText: text)
}

private void debug(String message) { if (logEnable) log.debug "${device.displayName}: ${message}" }

// ---- wire format -----------------------------------------------------------

private String varint(long n) {
    String out = ""
    while (n > 127) {
        out += String.format("%02X", ((n & 127) | 128) as int)
        n = n >> 7
    }
    return out + String.format("%02X", n as int)
}

private String vint(int field, int value) { return varint(field << 3) + varint(value) }

private String msg(int field, String hexBody) {
    return varint((field << 3) | 2) + varint((hexBody.length() / 2) as int) + hexBody
}

// SLIP: C0 delimits, so C0 and DB inside the payload are escaped.
private String frame(String hexBody) {
    String out = "C0"
    for (int i = 0; i < hexBody.length(); i += 2) {
        String b = hexBody.substring(i, i + 2)
        out += b == "C0" ? "DBDC" : b == "DB" ? "DBDD" : b
    }
    return out + "C0"
}

private List<Integer> unescape(String hex) {
    List<Integer> out = []
    for (int i = 0; i < hex.length(); i += 2) {
        int b = Integer.parseInt(hex.substring(i, i + 2), 16)
        if (b == 0xDB && i + 4 <= hex.length()) {
            i += 2
            b = Integer.parseInt(hex.substring(i, i + 2), 16) == 0xDC ? 0xC0 : 0xDB
        }
        out << b
    }
    return out
}

// Protobuf message -> list of [field number, Long or List of bytes]
private List fields(List b) {
    List out = []
    int i = 0
    while (i < b.size()) {
        long[] k = readVarint(b, i)
        i = k[1] as int
        int field = (k[0] >> 3) as int
        int wire = (k[0] & 7) as int
        long[] v
        switch (wire) {
            case 0:
                v = readVarint(b, i)
                i = v[1] as int
                out << [field, v[0]]
                break
            case 1: i += 8; break
            case 2:
                v = readVarint(b, i)
                int from = v[1] as int
                i = from + (v[0] as int)
                if (i > b.size()) throw new IllegalArgumentException("truncated field ${field}")
                out << [field, b.subList(from, i)]
                break
            case 5: i += 4; break
            default: throw new IllegalArgumentException("wire type ${wire}")
        }
    }
    return out
}

private long[] readVarint(List b, int i) {
    long result = 0
    int shift = 0
    while (true) {
        int c = b[i++] as int
        result |= ((c & 127) as long) << shift
        if (c < 128) return [result, i] as long[]
        shift += 7
    }
}

private String text(value) { return new String((value as List).collect { it as byte } as byte[], "UTF-8") }
