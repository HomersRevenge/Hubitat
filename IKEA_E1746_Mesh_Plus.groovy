/**
 * IKEA Tradfri Signal Repeater (E1746) Mesh Plus
 *
 * Modified copy of the "IKEA Tradfri Signal Repeater (E1746)" driver v5.8.1 by Dan Danache.
 * @see https://codeberg.org/dan-danache/hubitat/src/branch/main/ikea-zigbee-drivers
 *
 * Changes from the original:
 *  - adds a mesh health summary (neighbors, strong / weak links, children, link to hub) and an optional nightly scan
 *  - adjustable polling, spread out so that several repeaters do not all poll at the same moment
 *  - marks a dead repeater as offline sooner
 *  - fixes: empty neighbor / route tables, missing counter values, ping on a new device, malformed requests
 *  - counters are logged at Debug level only
 */
import groovy.transform.CompileStatic
import groovy.transform.Field

@Field static final String DRIVER_NAME = 'IKEA Tradfri Signal Repeater (E1746) Mesh Plus'
@Field static final String DRIVER_VERSION = 'plus-1.0.0'

// How often we check if the device is still alive
@Field static final String HEALTH_CHECK_SCHEDULE = '30 */10 * ? * *'

// How long to wait for the next part of the neighbors / routes table (seconds)
@Field static final Integer SCAN_TIMEOUT = 30

// Diagnostics cluster (0x0B05) attributes that hold plain counters
@Field static final Map<Integer, String> COUNTERS = [
    0x0000: 'resets',
    0x0100: 'macRxBcast',
    0x0101: 'macTxBcast',
    0x0106: 'apsRxBcast',
    0x0107: 'apsTxBcast',
    0x0112: 'nwkDropped',
    0x0117: 'memFailures',
    0x011B: 'macRetries'
]

metadata {
    definition(name:DRIVER_NAME, namespace:'custom', author:'Dan Danache (modified)', importUrl:'https://raw.githubusercontent.com/HomersRevenge/Hubitat/main/IKEA_E1746_Mesh_Plus.groovy') {
        capability 'Configuration'
        capability 'Refresh'
        capability 'SignalStrength'
        capability 'HealthCheck'
        capability 'PowerSource'

        // No fingerprint on purpose: select this driver by hand, so it never competes with the original one when pairing

        // Attributes for devices.Ikea_E1746
        attribute 'resets', 'number'
        attribute 'macRxBcast', 'number'
        attribute 'macTxBcast', 'number'
        attribute 'apsRxBcast', 'number'
        attribute 'apsTxBcast', 'number'
        attribute 'nwkDropped', 'number'
        attribute 'memFailures', 'number'
        attribute 'macRetries', 'number'

        // Mesh health, updated by each neighbors scan
        attribute 'meshStatus', 'enum', ['good', 'fair', 'poor', 'unknown']
        attribute 'neighborCount', 'number'
        attribute 'strongRouters', 'number'
        attribute 'weakRouters', 'number'
        attribute 'childCount', 'number'
        attribute 'hubLqi', 'number'
        attribute 'lastMeshScan', 'string'

        // Attributes for capability.HealthCheck
        attribute 'healthStatus', 'enum', ['offline', 'online', 'unknown']

        // Core attributes
        attribute 'networkRejoinCount', 'number'
    }

    // Commands for devices.Ikea_E1746
    command 'gatherNeighborsAndRoutes'

    // Commands for capability.FirmwareUpdate
    command 'updateFirmware'

    preferences {
        input(
            name:'helpInfo', type:'hidden',
            title:'''
            <div style="min-height:55px; background:transparent url('https://codeberg.org/dan-danache/hubitat/media/branch/main/ikea-zigbee-drivers/img/Ikea_E1746.webp') no-repeat left center;background-size:auto 55px;padding-left:60px">
                IKEA Tradfri Signal Repeater (E1746) Mesh Plus <small>1.0.0, based on v5.8.1</small><br>
                <small><div>
                • <a href="https://codeberg.org/dan-danache/hubitat/src/branch/main/ikea-zigbee-drivers#tradfri-signal-repeater-e1746" target="_blank">device details</a><br>
                • <a href="https://community.hubitat.com/t/release-ikea-zigbee-drivers/123853" target="_blank">community page</a><br>
                </div></small>
            </div>
            '''
        )
        input(
            name:'logLevel', type:'enum', title:'Log verbosity', required:true,
            description:'Select what messages appear in the "Logs" section',
            options:['1':'Debug - log everything', '2':'Info - log important events', '3':'Warning - log events that require attention', '4':'Error - log errors'],
            defaultValue:'1'
        )
        input(
            name:'pollMinutes', type:'enum', title:'Polling interval', required:true,
            description:'How often to read the counters and signal strength',
            options:['5':'5 minutes', '10':'10 minutes', '15':'15 minutes', '30':'30 minutes'],
            defaultValue:'10'
        )
        input(
            name:'nightlyScan', type:'bool', title:'Nightly mesh scan', required:true,
            description:'Update the mesh health once a day, between 03:00 and 04:59',
            defaultValue:true
        )
        input(
            name:'weakLqi', type:'number', title:'Weak link limit (LQI)', required:true, range:'1..255',
            description:'Links to routers with an LQI below this value count as weak',
            defaultValue:100
        )
    }
}

// ===================================================================================================================
// Implement default methods
// ===================================================================================================================

// Called when the device is first added
void installed() {
    log_warn 'Installing device ...'
    state.lastCx = DRIVER_VERSION
}

// Called when the "Save Preferences" button is clicked
void updated(boolean auto = false) {
    log_info "🎬 Saving preferences${auto ? ' (auto)' : ''} ..."

    unschedule()

    // Do not lose work that was in progress
    if (state.configPending) runIn 5, 'configureApply'
    if (state.scan) runIn SCAN_TIMEOUT, 'scanTimeout'

    if (logLevel == null) {
        logLevel = '1'
        device.updateSetting 'logLevel', [value:logLevel, type:'enum']
    }
    if (logLevel == '1') runIn 1800, 'logsOff'
    log_info "🛠️ Log verbosity = ${['1':'Debug', '2':'Info', '3':'Warning', '4':'Error'].get(logLevel)}"

    // Polling: start at a random moment, so that multiple repeaters don't all poll at once
    Random random = new Random()
    Integer poll = pollInterval()
    schedule "${random.nextInt(60)} ${random.nextInt(poll)}/${poll} * ? * *", 'poll'
    log_info "🛠️ Polling interval = ${poll} minutes"

    // Nightly mesh scan
    if (settings.nightlyScan != false) {
        schedule "${random.nextInt(60)} ${random.nextInt(60)} ${3 + random.nextInt(2)} ? * *", 'gatherNeighborsAndRoutes'
    }
    log_info "🛠️ Nightly mesh scan = ${settings.nightlyScan != false}"

    // Preferences for capability.HealthCheck
    schedule HEALTH_CHECK_SCHEDULE, 'healthCheck'
    sendEvent name:'checkInterval', value:offlineAfter(), unit:'second', descriptionText:"Health check interval is ${offlineAfter()} seconds"
}

// ===================================================================================================================
// Capabilities helpers
// ===================================================================================================================

// Handler method for scheduled job to disable debug logging
void logsOff() {
    log_info '⏲️ Automatically reverting log level to "Info"'
    device.updateSetting 'logLevel', [value:'2', type:'enum']
}

// Helpers for preferences
private Integer pollInterval() {
    return (settings.pollMinutes ?: '10') as Integer
}
private Integer weakLimit() {
    return (settings.weakLqi ?: 100) as Integer
}

// Helpers for capability.HealthCheck
// Seconds of silence after which the device is offline: three missed polls, but at least 30 minutes
private Integer offlineAfter() {
    return Math.max(30, pollInterval() * 3) * 60
}
void healthCheck() {
    log_debug '⏲️ Automatically running health check'
    Long lastRx = (state.lastRx ?: 0) as Long
    String healthStatus = lastRx == 0 ? 'unknown' : (now() - lastRx < offlineAfter() * 1000L ? 'online' : 'offline')
    utils_sendEvent name:'healthStatus', value:healthStatus, type:'physical', descriptionText:"Health status is ${healthStatus}"
}

// ===================================================================================================================
// Implement Capabilities
// ===================================================================================================================

// capability.Configuration
// Note: This method is also called when the device is initially installed
void configure(boolean auto = false) {
    log_warn "⚙️ Configuring device${auto ? ' (auto)' : ''} ..."
    // Clear data (keep firmwareMT information though)
    device.data*.key.each { if (it != 'firmwareMT') device.removeDataValue it }

    // Clear state
    state.clear()
    state.lastTx = 0
    state.lastRx = 0
    state.lastCx = DRIVER_VERSION
    state.configPending = true

    // Put device in identifying state (blinking LED)
    List<String> cmds = ["he raw 0x${device.deviceNetworkId} 0x01 0x01 0x0003 {014300 3C00}"]

    // Auto-refresh device state
    cmds += refreshCommands()
    utils_sendZigbeeCommands cmds

    // Apply configuration after the auto-refresh finishes
    runIn(cmds.findAll { !it.startsWith('delay') }.size() + 1, 'configureApply')
}
void configureApply() {
    log_info '⚙️ Finishing device configuration ...'
    state.remove 'configPending'
    List<String> cmds = ["he raw 0x${device.deviceNetworkId} 0x01 0x01 0x0003 {014300 3C00}"]

    // Auto-apply preferences
    updated true

    // Initialize attributes that have no value yet
    // Note: healthStatus becomes "online" when the first message is received from the device
    if (device.currentValue('healthStatus', true) == null) {
        utils_sendEvent name:'healthStatus', value:'unknown', type:'digital', descriptionText:'Health status initialized to unknown'
    }
    if (device.currentValue('powerSource', true) == null) {
        utils_sendEvent name:'powerSource', value:'unknown', type:'digital', descriptionText:'Power source initialized to unknown'
    }
    if (device.currentValue('networkRejoinCount', true) == null) {
        utils_sendEvent name:'networkRejoinCount', value:0, type:'digital', descriptionText:'Network rejoin count initialized to zero'
    }
    if (device.currentValue('meshStatus', true) == null) {
        utils_sendEvent name:'meshStatus', value:'unknown', type:'digital', descriptionText:'Mesh status initialized to unknown'
    }

    // Configuration for capability.PowerSource
    cmds += zigbee.readAttribute(0x0000, 0x0007) // PowerSource

    // Query Basic cluster attributes
    cmds += zigbee.readAttribute(0x0000, [0x0001, 0x0003, 0x0004, 0x4000]) // ApplicationVersion, HWVersion, ManufacturerName, SWBuildID
    cmds += zigbee.readAttribute(0x0000, [0x0005]) // ModelIdentifier
    cmds += zigbee.readAttribute(0x0000, [0x000A]) // ProductCode

    // Stop blinking LED
    cmds += "he raw 0x${device.deviceNetworkId} 0x01 0x01 0x0003 {014300 0000}"
    utils_sendZigbeeCommands cmds
}
/* groovylint-disable-next-line UnusedPrivateMethod */
private void autoConfigure() {
    log_warn "👁️ Detected that this device is not properly configured for this driver version (lastCx != ${DRIVER_VERSION})"
    configure true
}

// capability.Refresh
void refresh(boolean auto = false) {
    if (auto) log_debug '🎬 Refreshing device state (auto) ...'
    else log_info '🎬 Refreshing device state ...'
    utils_sendZigbeeCommands refreshCommands()
}

// Handler method for the polling job
void poll() {
    refresh true
}
private List<String> refreshCommands() {
    return zigbee.readAttribute(0x0B05, [0x0000, 0x0100, 0x0101, 0x0106, 0x0107, 0x0112, 0x0117, 0x011B, 0x011C, 0x011D])
}

// Implementation for devices.Ikea_E1746
// The neighbors table is read first and the routing table second. Reading them one after the other prevents two replies
// from being processed at the same time and overwriting each other's state.
void gatherNeighborsAndRoutes() {
    log_info '🎬 Gathering neighbors and routes ...'
    clearRows 'ka_neighbor_'
    clearRows 'ka_route_'
    state.devs = ['0000':'🏠 Hubitat Hub'] + (retrieveZigbeeDevices() ?: [:])
    state.remove 'neighbors'
    state.remove 'routes'
    state.scan = 'neighbors'
    runIn SCAN_TIMEOUT, 'scanTimeout'
    requestNeighbors 0
}
private void requestNeighbors(Integer startIndex) {
    utils_sendZigbeeCommands(["he raw 0x${device.deviceNetworkId} 0x00 0x00 0x0031 {55 ${utils_payload(startIndex, 2)}} {0x0000}"])
}
private void requestRoutes(Integer startIndex) {
    utils_sendZigbeeCommands(["he raw 0x${device.deviceNetworkId} 0x00 0x00 0x0032 {56 ${utils_payload(startIndex, 2)}} {0x0000}"])
}
private void clearRows(String prefix) {
    state*.key.findAll { it.startsWith(prefix) }.each { state.remove it }
}

// Called when the device did not send the (rest of the) table in time
void scanTimeout() {
    if (!state.scan) return
    log_warn "No reply from the device while reading the ${state.scan} table"
    if (state.scan == 'neighbors') finishNeighbors false
    else finishRoutes false
}
private void finishNeighbors(boolean complete) {
    if (complete) updateMeshHealth()
    state.neighbors = printWeirdTable 'ka_neighbor', 4, complete ? 'No neighbors' : 'Could not retrieve data'
    clearRows 'ka_neighbor_'

    // Continue with the routing table
    state.scan = 'routes'
    runIn SCAN_TIMEOUT, 'scanTimeout'
    requestRoutes 0
}
private void finishRoutes(boolean complete) {
    state.routes = printWeirdTable 'ka_route', 3, complete ? 'No routes' : 'Could not retrieve data'
    clearRows 'ka_route_'
    state.remove 'devs'
    state.remove 'scan'
    unschedule 'scanTimeout'
}

// Summarize the neighbors table: how well is this repeater connected to the rest of the mesh?
private void updateMeshHealth() {
    List rows = readRows 'ka_neighbor'   // Row: [Neighbor, name, Type, type, Relation, relation, LQI, lqi]
    List routers = rows.findAll { it[3] == 'Router' || it[3] == 'Coordinator' }
    Integer strong = routers.count { (it[7] as Integer) >= weakLimit() } as Integer
    Integer weak = routers.size() - strong
    Integer children = rows.count { it[3] == 'End-Device' && it[5] == 'Child' } as Integer
    List hub = rows.find { it[3] == 'Coordinator' }
    Integer hubLqi = hub ? hub[7] as Integer : 0
    String meshStatus = strong >= 3 ? 'good' : (strong >= 1 ? 'fair' : 'poor')

    utils_sendEvent name:'neighborCount', value:rows.size(), type:'physical', noInfo:true, descriptionText:"Neighbors = ${rows.size()}"
    utils_sendEvent name:'strongRouters', value:strong, type:'physical', noInfo:true, descriptionText:"Strong links to routers = ${strong}"
    utils_sendEvent name:'weakRouters', value:weak, type:'physical', noInfo:true, descriptionText:"Weak links to routers = ${weak}"
    utils_sendEvent name:'childCount', value:children, type:'physical', noInfo:true, descriptionText:"Devices connected through this repeater = ${children}"
    utils_sendEvent name:'hubLqi', value:hubLqi, type:'physical', noInfo:true, descriptionText:"Direct link to hub LQI = ${hubLqi}"
    utils_sendEvent name:'lastMeshScan', value:new Date().format('yyyy-MM-dd HH:mm', location.timeZone), type:'physical', noInfo:true, descriptionText:'Mesh scan completed'
    utils_sendEvent name:'meshStatus', value:meshStatus, type:'physical', descriptionText:"Mesh status is ${meshStatus} (${strong} strong and ${weak} weak links to routers)"
    if (strong == 0) log_warn 'This repeater has no strong link to the hub or to another router. Move it closer to one of them'
}
private Map<String, String> retrieveZigbeeDevices() {
    try {
         httpGet([uri:'http://127.0.0.1:8080/hub/zigbeeDetails/json']) { response ->
            response.data.devices.collectEntries { [(it.shortZigbeeId): it.name] }
        }
    } catch (Exception ex) {
        return ['ZZZZ': "Exception: ${ex}"]
    }
}
private int strLen(String str) {
    if (str == null) return 0
    String norm = str.replaceAll('\uFE0F', '')
    return norm.codePointCount(0, norm.length()) + norm.findAll(/[^\x00-\x7F]/).size()
}
private String strPad(String str, int width) {
    if (str == null) return '--'.padRight(width, ' ')
    return "${str}${' ' * (width - strLen(str))}"
}
private String printTable(List<List<String>> rows, Integer columnsNo) {
    if (!rows) return ''

    // Init columns width
    Map<Integer, Integer> widths = [:]
    (0..(columnsNo - 1)).each { widths[it] = 0 }

    // Calculate column widths
    rows.each { row -> widths.each { widths[it.key] = Math.max(it.value, strLen(row[it.key])) } }

    // Print table
    return rows.inject('') { ts, row -> ts + widths.inject('▸ ') { s, k, v -> s + (k == 0 ? '' : ' | ') + strPad(row[k], v) } + '\n' }
}
private List readRows(String stateKeyName) {
    List rows = []
    int i = 0
    while (true) {
        List row = state["${stateKeyName}_${i++}".toString()]
        if (!row) break
        rows.add row
    }
    return rows
}
private String printWeirdTable(String stateKeyName, Integer columnsNo, String emptyText) {
    List rows = readRows stateKeyName
    String data = '<style>@media (max-width: 840px) { .ka_div { overflow-x:scroll; padding:0 1px }}</style><div class="ka_div"><pre style="margin:0">'
    if (rows.size() == 0) {
        data += "▸ ${emptyText}\n"
    } else {
        List<List<String>> table = []
        rows.each { row ->
            List<String> record = []
            row.collate(2).each { record.add "${it[0]}:${it[1]}".toString() }
            table.add record
        }
        data += printTable(table, columnsNo)
    }
    return data + '</pre></div>'
}

// Implementation for capability.HealthCheck
void ping() {
    log_info 'ping ...'
    state.pingAt = now()
    utils_sendZigbeeCommands(zigbee.readAttribute(0x0000, 0x0000))
    log_debug '🎬 Ping command sent to the device; we\'ll wait 5 seconds for a reply ...'
    runIn 5, 'pingExecute'
}
void pingExecute() {
    Long lastRx = (state.lastRx ?: 0) as Long
    Long pingAt = (state.pingAt ?: 0) as Long
    state.remove 'pingAt'

    if (lastRx == 0) {
        log_warn 'Ping failed: no message was received since the device was last configured'
        return
    }
    String lastSeen = new Date(lastRx).format('yyyy-MM-dd HH:mm:ss', location.timeZone)
    if (lastRx >= pingAt) {
        log_info "Ping OK: last message received at ${lastSeen}"
        return
    }
    String offlineAt = new Date(lastRx + offlineAfter() * 1000L).format('yyyy-MM-dd HH:mm:ss', location.timeZone)
    log_warn "Ping failed: no reply within 5 seconds. Last message received at ${lastSeen}; marked as offline if still silent after ${offlineAt}"
}

// Implementation for capability.FirmwareUpdate
void updateFirmware() {
    log_info 'Looking for firmware updates ...'
    utils_sendZigbeeCommands zigbee.updateFirmware()
}

// ===================================================================================================================
// Handle incoming Zigbee messages
// ===================================================================================================================

void parse(String description) {
    log_debug "description=[${description}]"

    // Auto-Configure device: configure() was not called for this driver version
    if (state.lastCx != DRIVER_VERSION) {
        state.lastCx = DRIVER_VERSION
        runInMillis 1500, 'autoConfigure'
    }

    // Extract msg
    Map msg = [:]
    if (description.startsWith('zone status')) msg += [clusterInt:0x500, commandInt:0x00, isClusterSpecific:true]
    else if (description.startsWith('enroll request')) msg += [clusterInt:0x500, commandInt:0x01, isClusterSpecific:true]

    msg += zigbee.parseDescriptionAsMap description
    if (msg.containsKey('endpoint')) msg.endpointInt = Integer.parseInt(msg.endpoint, 16)
    if (msg.containsKey('sourceEndpoint')) msg.endpointInt = Integer.parseInt(msg.sourceEndpoint, 16)
    if (msg.containsKey('cluster')) msg.clusterInt = Integer.parseInt(msg.cluster, 16)
    if (msg.containsKey('command')) msg.commandInt = Integer.parseInt(msg.command, 16)
    log_debug "msg=[${msg}]"

    state.lastRx = now()

    // Parse for capability.HealthCheck
    if (device.currentValue('healthStatus', true) != 'online') {
        utils_sendEvent name:'healthStatus', value:'online', type:'digital', descriptionText:'Health status changed to online'
    }

    // If we sent a Zigbee command in the last 3 seconds, we assume that this Zigbee event is a consequence of this driver doing something
    // Therefore, we mark this event as "digital"
    String type = state.containsKey('lastTx') && (now() - state.lastTx < 3000) ? 'digital' : 'physical'

    switch (msg) {

        // ===== Events for devices.Ikea_E1746 =====

        case { contains it, [clusterInt:0x0B05, commandInt:0x01] }:
            processDiagnostics msg.attrInt, msg.value, type
            msg.additionalAttrs?.each { processDiagnostics it.attrInt, it.value, type }
            utils_processedZclMessage 'Read Attributes Response', 'Diagnostics counters'
            return

        case { contains it, [endpointInt:0x00, clusterInt:0x8031] }:
            processNeighbors msg.data
            return

        case { contains it, [endpointInt:0x00, clusterInt:0x8032] }:
            processRoutes msg.data
            return

        // ===== Events for capability.HealthCheck =====

        case { contains it, [clusterInt:0x0000, attrInt:0x0000] }:
            log_info '... pong'
            return

        // ===== Configuration for capability.PowerSource =====

        // Read Attributes Reponse: PowerSource
        case { contains it, [clusterInt:0x0000, commandInt:0x01, attrInt:0x0007] }:
            String powerSource = 'unknown'

            // PowerSource := { 0x00:Unknown, 0x01:MainsSinglePhase, 0x02:MainsThreePhase, 0x03:Battery, 0x04:DC, 0x05:EmergencyMainsConstantlyPowered, 0x06:EmergencyMainsAndTransferSwitch }
            switch (msg.value) {
                case ['01', '02', '05', '06']:
                    powerSource = 'mains'; break
                case '03':
                    powerSource = 'battery'; break
                case '04':
                    powerSource = 'dc'
            }
            utils_sendEvent name:'powerSource', value:powerSource, type:'digital', descriptionText:"Power source is ${powerSource}"
            utils_processedZclMessage 'Read Attributes Response', "PowerSource=${msg.value}"
            return

        // ===== Common messages (e.g.: received during pairing when we query the device for information) =====

        // Device_annce: Welcome back! let's sync state.
        case { contains it, [endpointInt:0x00, clusterInt:0x0013, commandInt:0x00] }:
            log_warn '🙋‍♂️ Rejoined the Zigbee mesh. Syncing device state ...'
            Integer networkRejoinCount = (device.currentValue('networkRejoinCount', true) ?: 0) + 1
            utils_sendEvent name:'networkRejoinCount', value:networkRejoinCount, descriptionText:"Incremented network rejoin count to ${networkRejoinCount}", type:'physical'
            refresh true
            return

        // Report/Read Attributes Response (Basic cluster)
        case { contains it, [clusterInt:0x0000, commandInt:0x01] }:
        case { contains it, [clusterInt:0x0000, commandInt:0x0A] }:
            utils_zigbeeDataValue(msg.attrInt, msg.value)
            msg.additionalAttrs?.each { utils_zigbeeDataValue(it.attrInt, it.value) }
            utils_processedZclMessage "${msg.commandInt == 0x0A ? 'Report' : 'Read'} Attributes Response", "cluster=0x${msg.cluster}, attribute=0x${msg.attrId}, value=${msg.value}"
            return

        // Mgmt_Leave_rsp
        case { contains it, [endpointInt:0x00, clusterInt:0x8034, commandInt:0x00] }:
            log_warn '💀 Device is leaving the Zigbee mesh. See you later, Aligator!'
            return

        // Ignore the following Zigbee messages
        case { contains it, [commandInt:0x0A, isClusterSpecific:false] }:              // ZCL: Attribute report we don't care about (configured by other driver)
        case { contains it, [commandInt:0x0B, isClusterSpecific:false] }:              // ZCL: Default Response
        case { contains it, [clusterInt:0x0003, commandInt:0x01] }:                    // ZCL: Identify Query Command
        case { contains it, [clusterInt:0x0003, commandInt:0x04] }:                    // ZCL: Write Attribute Response (IdentifyTime)
            utils_processedZclMessage 'Ignored', "endpoint=0x${msg.sourceEndpoint ?: msg.endpoint}, manufacturer=0x${msg.manufacturerId ?: '0000'}, cluster=0x${msg.clusterId ?: msg.cluster}, command=0x${msg.command}, data=${msg.data}"
            return

        case { contains it, [endpointInt:0x00, clusterInt:0x0000] }:  // ZDP: NWK_addr_req
        case { contains it, [endpointInt:0x00, clusterInt:0x0002] }:  // ZDP: Node_Desc_req
        case { contains it, [endpointInt:0x00, clusterInt:0x0006] }:  // ZDP: Match_Desc_req
        case { contains it, [endpointInt:0x00, clusterInt:0x8001] }:  // ZDP: IEEE_addr_rsp
        case { contains it, [endpointInt:0x00, clusterInt:0x8004] }:  // ZDP: Simple_Desc_rsp
        case { contains it, [endpointInt:0x00, clusterInt:0x8005] }:  // ZDP: Active_EP_rsp
        case { contains it, [endpointInt:0x00, clusterInt:0x801F] }:  // ZDP: Parent_annce_rsp
        case { contains it, [endpointInt:0x00, clusterInt:0x8021] }:  // ZDP: Mgmt_Bind_rsp
        case { contains it, [endpointInt:0x00, clusterInt:0x8022] }:  // ZDP: Mgmt_Unbind_rsp
        case { contains it, [endpointInt:0x00, clusterInt:0x8038] }:  // ZDP: Mgmt_NWK_Update_notify
            utils_processedZdpMessage 'Ignored', "endpoint=0x${msg.sourceEndpoint ?: msg.endpoint}, manufacturer=0x${msg.manufacturerId ?: '0000'}, cluster=0x${msg.clusterId ?: msg.cluster}, command=0x${msg.command}, data=${msg.data}"
            return

        // ===== Unexpected Zigbee message =====
        default:
            log_debug "🚩 Sent unexpected Zigbee message: description=${description}, msg=${msg}"
    }
}

private void processDiagnostics(Integer attrInt, String value, String type) {
    if (attrInt == null || !value) return // Attribute not supported by the device
    Long number = Long.parseLong value, 16

    if (COUNTERS.containsKey(attrInt)) {
        String name = COUNTERS[attrInt]
        utils_sendEvent name:name, value:number, type:type, noInfo:(name != 'resets'), descriptionText:"${name} = ${number}"
    } else if (attrInt == 0x011C) {
        utils_sendEvent name:'lqi', value:number, type:type, noInfo:true, descriptionText:"Signal LQI is ${number}"
    } else if (attrInt == 0x011D) {
        Integer rssi = number > 127 ? number - 256 : number // Signed 8-bit value
        utils_sendEvent name:'rssi', value:rssi, type:type, noInfo:true, descriptionText:"Signal RSSI is ${rssi}"
    }
}
private void processNeighbors(List<String> data) {
    if (state.scan != 'neighbors') return // Not requested by this driver, or too late
    if (!data || data.size() < 5 || data[1] != '00') {
        log_warn "Device refused to send the neighbors table: data=${data}"
        finishNeighbors false
        return
    }

    Integer totalEntries = Integer.parseInt data[2], 16
    Integer startIndex = Integer.parseInt data[3], 16
    Integer includedEntries = Math.min(Integer.parseInt(data[4], 16), (data.size() - 5).intdiv(22) as Integer)
    utils_processedZdpMessage 'Neighbors Table Response', "totalEntries=${totalEntries}, startIndex=${startIndex}, includedEntries=${includedEntries}"

    Integer pos = 5
    includedEntries.times {
        List neighbor = []
        String neighborKey = data[(pos + 16)..(pos + 17)].reverse().join()
        neighbor += ['Neighbor', state.devs?.get(neighborKey) ?: "Unknown (${neighborKey})".toString()]

        String octet = Integer.toBinaryString(Integer.parseInt(data[pos + 18], 16)).padLeft(8, '0')
        String deviceType = 'Unknown'
        switch (Integer.parseInt(octet.substring(6, 8), 2)) {
            case 0x00:
                deviceType = 'Coordinator'; break
            case 0x01:
                deviceType = 'Router'; break
            case 0x02:
                deviceType = 'End-Device'; break
        }
        neighbor += ['Type', deviceType]

        String relationship = 'Unknown'
        switch (Integer.parseInt(octet.substring(1, 4), 2)) {
            case 0x00:
                relationship = 'Parent'; break
            case 0x01:
                relationship = 'Child'; break
            case 0x02:
                relationship = 'Sibling'; break
            case 0x03:
                relationship = 'Unknown'; break
            case 0x04:
                relationship = 'Previous Child'; break
        }
        neighbor += ['Relation', relationship]

        // Depth, LQI
        neighbor += ['LQI', Integer.parseInt(data[pos + 21], 16)]
        pos += 22

        state["ka_neighbor_${startIndex++}".toString()] = neighbor
    }

    // Get next batch
    if (includedEntries > 0 && startIndex < totalEntries) {
        runIn SCAN_TIMEOUT, 'scanTimeout'
        requestNeighbors startIndex
    } else finishNeighbors true
}
private void processRoutes(List<String> data) {
    if (state.scan != 'routes') return // Not requested by this driver, or too late
    if (!data || data.size() < 5 || data[1] != '00') {
        log_warn "Device refused to send the routes table: data=${data}"
        finishRoutes false
        return
    }

    Integer totalEntries = Integer.parseInt data[2], 16
    Integer startIndex = Integer.parseInt data[3], 16
    Integer includedEntries = Math.min(Integer.parseInt(data[4], 16), (data.size() - 5).intdiv(5) as Integer)
    utils_processedZdpMessage 'Routing Table Response', "totalEntries=${totalEntries}, startIndex=${startIndex}, includedEntries=${includedEntries}"

    Integer pos = 5
    includedEntries.times {
        List route = []
        String destKey = data[pos..(pos + 1)].reverse().join()
        route += ['Destination', state.devs?.get(destKey) ?: "Unknown (${destKey})".toString()]
        String firstHopKey = data[(pos + 3)..(pos + 4)].reverse().join()
        route += ['First Hop', state.devs?.get(firstHopKey) ?: "Unknown (${firstHopKey})".toString()]

        String octet = Integer.toBinaryString(Integer.parseInt(data[pos + 2], 16)).padLeft(8, '0').reverse()
        String routeStatusBinary = octet.substring(0, 3).reverse()
        String routeStatus = 'Reserved'
        switch (routeStatusBinary) {
            case '000':
                routeStatus = 'Active'
                break
            case '001':
                routeStatus = 'Discovery underway'
                break
            case '010':
                routeStatus = 'Discovery failed'
                break
            case '011':
                routeStatus = 'Inactive'
                break
            case '100':
                routeStatus = 'Validation underway'
                break
        }
        route += ['Status', routeStatus]
        pos += 5

        state["ka_route_${startIndex++}".toString()] = route
    }

    // Get next batch
    if (includedEntries > 0 && startIndex < totalEntries) {
        runIn SCAN_TIMEOUT, 'scanTimeout'
        requestRoutes startIndex
    } else finishRoutes true
}

// ===================================================================================================================
// Logging helpers (something like this should be part of the SDK and not implemented by each driver)
// ===================================================================================================================

private void log_debug(String message) {
    if (logLevel == '1') log.debug "${device.displayName} ${message.uncapitalize()}"
}
private void log_info(String message) {
    if (logLevel <= '2') log.info "${device.displayName} ${message.uncapitalize()}"
}
private void log_warn(String message) {
    if (logLevel <= '3') log.warn "${device.displayName} ${message.uncapitalize()}"
}
private void log_error(String message) {
    log.error "${device.displayName} ${message.uncapitalize()}"
}

// ===================================================================================================================
// Helper methods (keep them simple, keep them dumb)
// ===================================================================================================================

private void utils_sendZigbeeCommands(List<String> cmds) {
    if (cmds.empty) return
    List<String> send = delayBetween(cmds.findAll { !it.startsWith('delay') }, 1000)
    log_debug "◀ Sending Zigbee messages: ${send}"
    state.lastTx = now()
    sendHubCommand new hubitat.device.HubMultiAction(send, hubitat.device.Protocol.ZIGBEE)
}
private void utils_sendEvent(Map event) {
    boolean noInfo = event.remove('noInfo') == true
    if (!noInfo && (device.currentValue(event.name, true) != event.value || event.isStateChange)) {
        log_info "${event.descriptionText} [${event.type}]"
    } else {
        log_debug "${event.descriptionText} [${event.type}]"
    }
    sendEvent event
}
private void utils_dataValue(String key, String value) {
    if (value == null || value == '') return
    log_debug "Update data value: ${key}=${value}"
    updateDataValue key, value
}
private void utils_zigbeeDataValue(Integer attrInt, String value) {
    switch (attrInt) {
        case 0x0001: utils_dataValue 'application', value; return
        case 0x0003: utils_dataValue 'hwVersion', value; return
        case 0x0004: utils_dataValue 'manufacturer', value; return
        case 0x000A: utils_dataValue 'type', "${value ? (value.split('') as List).collate(2).collect { "${Integer.parseInt(it.join(), 16) as char}" }.join() : ''}"; return
        case 0x0005: utils_dataValue 'model', value; return
        case 0x4000: utils_dataValue 'softwareBuild', value; return
    }
}
private void utils_processedZclMessage(String type, String details) {
    log_debug "▶ Processed ZCL message: type=${type}, ${details}"
}
private void utils_processedZdpMessage(String type, String details) {
    log_debug "▶ Processed ZDO message: type=${type}, ${details}"
}
private String utils_payload(String value) {
    return value.replace('0x', '').split('(?<=\\G.{2})').reverse().join('')
}
private String utils_payload(Integer value, Integer size = 4) {
    return utils_payload(Integer.toHexString(value).padLeft(size, '0'))
}

// switch/case syntactic sugar
@CompileStatic private boolean contains(Map msg, Map spec) {
    return msg.keySet().containsAll(spec.keySet()) && spec.every { it.value == msg[it.key] }
}
