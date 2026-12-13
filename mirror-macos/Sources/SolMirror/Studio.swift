import AppKit
import SwiftUI
import MirrorCore

struct ToolResult: Sendable {
    let success:Bool
    let data:Data
    var line:String { String(decoding:data,as:UTF8.self).trimmingCharacters(in:.whitespacesAndNewlines) }
}
enum Tools {
    static let root = Bundle.main.resourceURL!.appendingPathComponent("engine")
    static let adb = root.appendingPathComponent("adb")
    static func call(_ args:[String], pin:String?=nil, timeout:Double=8) async -> ToolResult {
        await Task.detached(priority:.userInitiated) {
            let task=Process(), response=Pipe(), input=Pipe()
            task.executableURL=adb
            task.arguments=args
            task.standardOutput=response
            task.standardError=FileHandle.nullDevice
            task.standardInput=input
            do {
                try task.run()
                if let pin { try? input.fileHandleForWriting.write(contentsOf:Data((pin+"\n").utf8)) }
                try? input.fileHandleForWriting.close()
                DispatchQueue.global().asyncAfter(deadline:.now()+timeout) { if task.isRunning { task.terminate() } }
                let data=response.fileHandleForReading.readDataToEndOfFile()
                task.waitUntilExit()
                return ToolResult(success:task.terminationStatus==0,data:data)
            } catch { return ToolResult(success:false,data:Data()) }
        }.value
    }
}

@MainActor final class Studio: ObservableObject {
    @Published var phones:[Phone]=[]
    @Published var selection:String?
    @Published var screens:[Screen]=[]
    @Published var preview:NSImage?
    @Published var notice="连接已授权的 Android 设备后，选择一台手机。"
    @Published var streams:[String:Process]=[:]
    @Published var lastPreview:Date?
    @Published var reference:NSImage?
    @Published var referenceDate:Date?
    private var sharingKey:String?
    private var wantedProfiles:[String:Profile]=[:]
    private var automaticRetry: [String:Date]=[:]
    private var stopCount=0
    @Published var profile=Profile()
    @Published var pairing=false
    @Published var navigating=false
    @Published var autoPreview=false
    @Published var recording=Set<String>()
    private var autoStart=Set<String>()
    private var scanning=false
    private var reading=false
    private var scanTask:Task<Void,Never>?
    private var restart=Set<String>()
    private var wanted=Set<String>()
    private var handoffID=UUID()
    private var allowedDevices:Set<String>? {
        let args=CommandLine.arguments
        guard let i=args.firstIndex(of:"--only-devices"), i+1<args.count else { return nil }
        return Set(args[i+1].split(separator:",").map(String.init))
    }
    var selected:Phone? { phones.first { $0.id==selection } }
    func launch() {
        guard scanTask==nil else { return }
        autoStart=Set(UserDefaults.standard.stringArray(forKey:"mirrorOnConnect") ?? [])
        scanTask=Task { [weak self] in
            while !Task.isCancelled {
                await self?.scan()
                do { try await Task.sleep(for:.seconds(NSApp.isActive ? 3 : 6)) } catch { return }
            }
        }
    }
    func scan() async {
        guard !scanning else { return }
        scanning=true
        let scanGeneration=stopCount
        defer { scanning=false }
        let reply=await Tools.call(["devices","-l"])
        guard reply.success else { notice="无法读取设备列表。请检查 Android 调试服务。";return }
        let incoming=Phone.list(reply.line).filter{ allowedDevices?.contains($0.serial) ?? true }
        let old=selected
        let prev=phones
        if phones != incoming { phones=incoming }
        for device in prev where !incoming.contains(device) {
            for key in Array(streams.keys) where key.hasPrefix(device.id+"#") {
                if key==token(device,.main),wanted.contains(key),!recording.contains(key) {
                    restart.insert(device.id)
                }
                stop(key)
            }
        }
        if (selection==nil || (old==nil && selected != nil)),let first=selected ?? incoming.first(where:\.ready) ?? incoming.first {
            choose(first)
        } else if let old, selected != old {
            preview=nil;lastPreview=nil;reference=nil;referenceDate=nil;screens=[];handoffID=UUID()
            if let now=selected,now.ready { choose(now) } else { notice="设备已断开。原窗口的操作不会转交其他手机。" }
        } else if let phone=selected,phone.ready,NSApp.isActive {
            if autoPreview && isLive(phone,.main) { await capture(phone,manual:false) }
            await refreshDisplays(phone)
        }
        for phone in incoming where phone.ready && !isLive(phone,.main) {
            let returning=restart.contains(phone.id)
            if returning || (autoStart.contains(phone.id) && !prev.contains(phone)) {
                restart.remove(phone.id)
                let now=Date()
                if returning, let previous=automaticRetry[phone.id],now.timeIntervalSince(previous)<25 {
                    if phone==selected {notice="连接持续不稳定，已停止自动重连。请检查设备后手动打开。"}
                    continue
                }
                automaticRetry[phone.id]=now
                Task { [weak self] in
                    guard let self, self.stopCount==scanGeneration else {return}
                    await self.start(phone,.main,automatic:true)
                }
            }
        }
    }
    func choose(_ phone:Phone) {
        selection=phone.serial
        handoffID=UUID()
        lastPreview=nil
        reference=nil;referenceDate=nil
        preview=nil
        autoPreview=false
        screens=[]
        notice=phone.ready ? "已选中 "+phone.name+"。镜像窗口与此设备绑定。" : "请在手机上确认 USB 调试授权。"
        profile=Profile()
        profile.mode=Mode(rawValue:UserDefaults.standard.object(forKey:"quality-"+phone.id) as? Int ?? 1) ?? .desk
        if phone.ready { Task { await refreshDisplays(phone) } }
    }
    func quality(_ value:Mode,_ phone:Phone) {
        profile.mode=value
        UserDefaults.standard.set(value.rawValue,forKey:"quality-"+phone.id)
    }
    func auto(_ phone:Phone) -> Bool { autoStart.contains(phone.id) }
    func toggleAuto(_ phone:Phone,_ on:Bool) {
        objectWillChange.send()
        if on { autoStart.insert(phone.id) } else { autoStart.remove(phone.id);restart.remove(phone.id) }
        UserDefaults.standard.set(Array(autoStart),forKey:"mirrorOnConnect")
    }
    func refreshDisplays(_ phone:Phone) async {
        let result=await Tools.call(phone.route+["shell","cmd","display","get-displays"])
        guard phone==selected,result.success else { return }
        let current=Screen.owned(result.line)
        for screen in screens where !current.contains(screen) { stop(token(phone,screen)) }
        if screens != current { screens=current }
    }
    func capture(_ phone:Phone,manual:Bool=true) async {
        guard !reading, selected==phone,phone.ready else { return }
        reading=true
        defer { reading=false }
        let id=handoffID
        let shot=await Tools.call(phone.route+["exec-out","screencap","-p"])
        guard id==handoffID,phone==selected else { return }
        if shot.success,shot.data.starts(with:[137,80,78,71]),let image=NSImage(data:shot.data) {
            preview=image;lastPreview=Date()
            if manual { notice="已刷新主屏预览。切换设备后清除，仅保留在内存中。" }
        } else { preview=nil;lastPreview=nil;notice="当前没有可用画面，请检查设备状态。" }
    }
    func open(_ panel:Panel,phone:Phone) async {
        guard phone==selected,phone.ready,!navigating else { return }
        navigating=true;defer { navigating=false }
        let request=handoffID
        let result=await Tools.call(panel.arguments(phone),timeout:15)
        guard phone==selected,request==handoffID else { return }
        if result.success && result.line.contains("Status: ok") && !result.line.contains("Error:") {
            notice="已向 \(phone.name) 请求打开「\(panel.title)」。请在手机或镜像中核对。"
        } else { notice="未打开指定页面，请确认这台手机安装了 Sol Next 0.3.6（1032）或更新版本。" }
    }
    func nav(_ code:Int,phone:Phone) async {
        guard selected==phone,isLive(phone,.main),[3,4,187].contains(code),!passive.contains(token(phone,.main)) else { return }
        let result=await Tools.call(phone.route+["shell","input","-d","0","keyevent",String(code)])
        if !result.success && phone==selected { notice="未能发送导航按键，请检查设备连接。" }
    }
    func token(_ phone:Phone,_ screen:Screen)->String { phone.serial+"#"+String(screen.id) }
    func isLive(_ phone:Phone,_ screen:Screen)->Bool { streams[token(phone,screen)] != nil }
    func controllable(_ phone:Phone)->Bool { isLive(phone,.main) && !passive.contains(token(phone,.main)) }
    @Published private var passive=Set<String>()
    private var opening=[String:UUID]()
    private let startup=EngineStartupQueue()
    func checkpoint() {
        reference=preview;referenceDate=lastPreview
        notice="已保留当前画面。在手机上继续操作，随后可与新画面对照。"
    }
    func clearCheckpoint() {reference=nil;referenceDate=nil}
    func observeGroup(_ phone:Phone) async {
        let generation=stopCount
        let handoff=handoffID
        let items=screens
        let area=NSScreen.main?.visibleFrame ?? NSRect(x:0,y:0,width:1280,height:760)
        let across=max(1,min(items.count,4))
        let cellWidth=Int(area.width)/across
        let height=min(Int(area.height)-90,Int(CGFloat(cellWidth-24)*1.92))
        for (i,screen) in items.enumerated() {
            guard !Task.isCancelled,generation==stopCount,selected==phone,handoff==handoffID else {return}
            if screens.contains(screen),!isLive(phone,screen) {
                guard await start(phone,screen,placement:(12+(i%across)*cellWidth,height)) else {return}
            }
        }
    }
    @discardableResult
    func start(_ phone:Phone,_ screen:Screen,record:String?=nil,automatic:Bool=false,placement:(Int,Int)?=nil) async -> Bool {
        let generation=stopCount
        let key=token(phone,screen)
        guard phone.ready,phones.contains(phone),automatic || selected==phone else { return false }
        if opening[key] != nil || streams[key] != nil {return true}
        let request=UUID()
        opening[key]=request
        defer { if opening[key]==request {opening[key]=nil} }
        let selectedAtStart=handoffID
        var config=phone==selected ? profile : Profile()
        if phone != selected { config.mode=Mode(rawValue:UserDefaults.standard.object(forKey:"quality-"+phone.id) as? Int ?? 1) ?? .desk }
        if automatic {
            // A returning phone can resume observation, never enable new control, clipboard or audio.
            if let previous=wantedProfiles[key] {config=previous} else {config.readOnly=true}
            config.clipboard=false; config.sound=false; config.screenOff=false
        }
        return await startup.run(device:phone.id) { [weak self,config] in
            guard let self else {return false}
            return await self.launchEngine(phone,screen,key:key,config:config,record:record,placement:placement) {
                !Task.isCancelled && self.opening[key]==request && generation==self.stopCount &&
                self.phones.contains(phone) && (automatic || (self.selected==phone && self.handoffID==selectedAtStart))
            }
        }
    }

    private func launchEngine(_ phone:Phone,_ screen:Screen,key:String,config:Profile,record:String?,
                              placement:(Int,Int)?, current:()->Bool) async -> Bool {
        // Stale queued requests have no side effects. Leave the lane usable by a newer selection.
        guard current(),streams[key]==nil else {return true}
        let check=await Tools.call(["devices","-l"])
        guard current() else {return true}
        guard check.success,Phone.list(check.line).contains(phone) else {
            if selected==phone {notice="设备连接已改变，未启动镜像。"}
            return false
        }
        if screen != .main {
            let info=await Tools.call(phone.route+["shell","cmd","display","get-displays"])
            guard current() else {return true}
            guard info.success,Screen.owned(info.line).contains(screen) else {
                if selected==phone {notice="这块虚拟屏已经关闭。"}
                return true
            }
        }
        let probeArgs=ServerHandshake.command(for:phone)
        func sample() async -> ServerHandshake.Probe? {
            let response=await Tools.call(probeArgs,timeout:0.9)
            return response.success ? ServerHandshake.Probe(response.line) : nil
        }
        let baseline=await sample()
        guard current() else {return true}
        guard let baseline,var handshake=ServerHandshake(baseline:baseline) else {
            if selected==phone {notice="设备端镜像引擎仍在初始化或连接不可用，请稍后再试。"}
            return false
        }
        let share=screen == .main && !config.readOnly && config.clipboard
        if share, let existing=sharingKey, existing != key {
            notice="另一台手机正在同步剪贴板。请先结束那台的镜像，或关闭本次剪贴板同步。"
            return false
        }
        let engine=Process()
        engine.executableURL=Tools.root.appendingPathComponent("scrcpy")
        var args=config.stream(phone:phone,screen:screen,record:record)
        if let (x,h)=placement {
            args.removeAll { $0.hasPrefix("--window-height=") }
            args += ["--window-x=\(x)","--window-y=52","--window-height=\(max(300,h))"]
        }
        engine.arguments=args
        var env=ProcessInfo.processInfo.environment
        env["ADB"]=Tools.adb.path
        env["SCRCPY_SERVER_PATH"]=Tools.root.appendingPathComponent("scrcpy-server").path
        engine.environment=env
        engine.standardInput=FileHandle.nullDevice
        engine.standardOutput=FileHandle.nullDevice
        engine.standardError=FileHandle.nullDevice
        engine.terminationHandler={ [weak self] p in
            Task { @MainActor in
                guard let self,self.streams[key]===p else { return }
                self.streams[key]=nil
                self.passive.remove(key)
                let recorded=self.recording.remove(key) != nil
                let stopped = self.wanted.remove(key) == nil
                if key==self.sharingKey { self.sharingKey=nil }
                if p.terminationStatus==2,screen == .main,!stopped,!recorded { self.restart.insert(phone.id) }
                if !self.restart.contains(phone.id) { self.wantedProfiles[key]=nil }
                if phone==self.selected {
                    self.notice=(stopped || p.terminationStatus==0) ? (recorded ? "录制已结束，请检查所选文件。" : "已关闭镜像。") :
                        (p.terminationStatus==2 ? "设备连接断开。" : "镜像未能保持连接，请确认屏幕可用，或改用兼容键盘和节能画质。")
                }
            }
        }
        do {
            try engine.run()
            streams[key]=engine
            wanted.insert(key)
            if share { sharingKey=key }
            wantedProfiles[key]=config
            if config.readOnly || screen != .main { passive.insert(key) }
            if record != nil { recording.insert(key) }
            if phone==selected { notice="已启动 \(screen == .main ? "主屏" : screen.label) 镜像进程。" }
        } catch {notice="未找到可用的本机镜像引擎。";return false}

        // Only hold this device's lane for server setup, never for the lifetime of the window.
        let deadline=ContinuousClock.now.advanced(by:.seconds(4))
        while ContinuousClock.now < deadline {
            guard current(),streams[key]===engine,engine.isRunning else {break}
            let probe=await sample()
            guard current(),streams[key]===engine,engine.isRunning else {break}
            if handshake.observe(probe) {return true}
            do {try await Task.sleep(for:.milliseconds(55))} catch {break}
        }
        if !current() {
            if streams[key]===engine,wanted.contains(key),engine.isRunning {stop(key)}
        } else if streams[key]===engine,engine.isRunning,phone==selected {
            notice="未确认设备端镜像服务已完成初始化，已暂停后续窗口。请检查当前画面后重试。"
        }
        return false
    }
    func stop(_ key:String) {
        opening[key]=nil
        wanted.remove(key)
        if let p=streams[key],p.isRunning { p.interrupt() }
    }
    func stopAll() {
        stopCount+=1;opening.removeAll();restart.removeAll();wantedProfiles.removeAll()
        for key in Array(streams.keys) { stop(key) }
    }
    func wifi(_ target:String,pin:String?) async -> Bool {
        guard let addr=Network.endpoint(target), !pairing else {notice="请输入手机显示的 IPv4 地址和端口。";return false}
        pairing=true;defer{pairing=false}
        let pairingMode=pin != nil
        if let pin, pin.count != 6 || !pin.allSatisfy({ $0.isASCII && $0.isNumber }) {notice="请输入 6 位配对码。";return false}
        let r=await Tools.call([pairingMode ? "pair" : "connect",addr],pin:pin,timeout:25)
        let ok=r.success && (pairingMode ? r.line.contains("Successfully paired") : r.line.contains("connected to"))
        notice=ok ? (pairingMode ? "配对成功，请输入无线调试主页面的连接地址。" : "无线连接已建立。") : "连接未成功，请核对地址、端口和配对码有效期。"
        if ok { await scan() }
        return ok
    }
}
