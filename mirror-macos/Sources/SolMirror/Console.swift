import SwiftUI
import AppKit
import MirrorCore
import UniformTypeIdentifiers

@main struct SolMirrorApp:App {
    @StateObject private var desk=Studio()
    var body:some Scene {
        Window("Sol Next · 设备工作台",id:"desk") {
            Console().environmentObject(desk).frame(minWidth:880,minHeight:640)
                .onAppear { desk.launch() }
                .onReceive(NotificationCenter.default.publisher(for:NSApplication.willTerminateNotification)) { _ in desk.stopAll() }
        }.defaultSize(width:996,height:704).windowStyle(.hiddenTitleBar)
        .commands {
            CommandMenu("设备") {
                Button("刷新设备") { Task { await desk.scan() } }.keyboardShortcut("r")
                Button("停止全部镜像"){desk.stopAll()}.disabled(desk.streams.isEmpty)
            }
        }
        MenuBarExtra("Sol Next",systemImage:desk.streams.isEmpty ? "iphone.gen3" : "rectangle.on.rectangle.angled") {
            Status().environmentObject(desk)
        }
    }
}

struct Status:View {
    @EnvironmentObject var desk:Studio
    @Environment(\.openWindow) var openWindow
    func show() { openWindow(id:"desk");NSApp.activate(ignoringOtherApps:true) }
    var body:some View {
        Button("设备工作台"){show()}.keyboardShortcut("1")
        Divider()
        if desk.phones.isEmpty {Text("等待连接")}
        ForEach(desk.phones) { phone in
            Button("\(phone.name) · \(phone.id.suffix(6))\(desk.isLive(phone,.main) ? "　●" : "")") {
                desk.choose(phone);show()
            }
        }
        Divider()
        Button("停止全部镜像"){desk.stopAll()}.disabled(desk.streams.isEmpty)
        Button("退出 Sol Next 镜像") {desk.stopAll();NSApp.terminate(nil)}.keyboardShortcut("q")
    }
}

extension Color {
    static let sol=Color(red:0.16,green:0.38,blue:0.98)
    static let ink=Color(red:0.06,green:0.10,blue:0.19)
}
private struct Cell:ViewModifier {
    func body(content:Content)->some View {
        content.padding(15).background(.background,in:RoundedRectangle(cornerRadius:15))
            .overlay(RoundedRectangle(cornerRadius:15).stroke(.primary.opacity(0.085)))
    }
}
struct Console:View {
    @EnvironmentObject var desk:Studio
    @Environment(\.colorScheme) private var scheme
    @State var comparing=false
    @State var network=false
    @State var options=false
    var body:some View {
        HStack(spacing:0) {
            devices
            Divider()
            VStack(spacing:14) {
                if let phone=desk.selected,phone.ready {
                    header(phone)
                    HStack(alignment:.top,spacing:17) {
                        monitor(phone).frame(width:248)
                        ScrollView {
                            VStack(spacing:13) {
                                commands(phone)
                                displays(phone)
                                controls(phone)
                            }.padding(1)
                        }.scrollIndicators(.never)
                    }
                } else {empty}
                HStack(spacing:8) {
                    Image(systemName:"info.circle").foregroundStyle(.secondary)
                    Text(desk.notice).font(.callout).lineLimit(2)
                    Spacer()
                }.frame(minHeight:30)
            }.padding(.horizontal,22).padding(.top,31).padding(.bottom,12)
                .frame(maxWidth:.infinity,maxHeight:.infinity)
                .background(scheme == .dark ? Color(white:0.115) : Color(red:0.96,green:0.97,blue:0.987))
        }
        .sheet(isPresented:$comparing) {
            VStack(alignment:.leading,spacing:16) {
                HStack {
                    Label("画面核对",systemImage:"rectangle.split.2x1").font(.title2.bold())
                    Spacer()
                    if let phone=desk.selected {Button("刷新当前画面"){Task {await desk.capture(phone)}}}
                    Button("完成"){comparing=false}.keyboardShortcut(.defaultAction)
                }
                if let first=desk.reference,let next=desk.preview {
                    HStack(spacing:18) {
                        comparisonFrame("标记时",first,desk.referenceDate)
                        comparisonFrame("当前预览",next,desk.lastPreview)
                    }
                    Button("导出这两帧…") { exportPair(first,next) }
                    Text("只在本机内存里对照。请核实业务回执再决定是否需要下一步。").foregroundStyle(.secondary)
                } else { Text("设备已切换或暂时没有可用预览。") }
            }.padding(22).frame(width:650,height:588)
        }
        .sheet(isPresented:$network) { WifiSheet().environmentObject(desk) }
        .sheet(isPresented:$options) { if let phone=desk.selected { Preferences(phone:phone).environmentObject(desk) } }
    }
    func exportPair(_ first:NSImage,_ next:NSImage) {
        let dialog=NSSavePanel()
        dialog.allowedContentTypes=[.png]
        dialog.nameFieldStringValue="Sol-Next-\(Int(Date().timeIntervalSince1970)).png"
        dialog.message="导出的图片包含两张完整主屏画面。请在保存或分享前核对内容。"
        let device=desk.selected
        let before=desk.referenceDate,after=desk.lastPreview
        dialog.begin { response in
            guard response == .OK,let url=dialog.url,let device,desk.selected==device else {return}
            let card=VStack(alignment:.leading,spacing:18) {
                Text("Sol Next    /    画面核对").font(.title.bold())
                HStack(spacing:24) {
                    comparisonFrame("标记时",first,before)
                    comparisonFrame("当前预览",next,after)
                }
            }.padding(30).frame(width:920,height:960).background(Color.white)
              .environment(\.colorScheme,.light).foregroundStyle(Color.black)
            let renderer=ImageRenderer(content:card)
            renderer.scale=2
            guard let cg=renderer.cgImage,let data=NSBitmapImageRep(cgImage:cg).representation(using:.png,properties:[:]) else {
                desk.notice="未生成对照图，画面仍保留在窗口中。";return
            }
            do {
                try data.write(to:url,options:.atomic)
                desk.notice="已保存 \(url.lastPathComponent)。"
            } catch { desk.notice="未能写入所选位置，画面仍保留在窗口中。" }
        }
    }
    func comparisonFrame(_ name:String,_ image:NSImage,_ date:Date?) -> some View {
        VStack(spacing:8) {
            HStack { Text(name).fontWeight(.medium);Spacer()
                if let date {Text(date,format:.dateTime.hour().minute().second()).monospacedDigit().foregroundStyle(.secondary)}
            }
            Image(nsImage:image).resizable().scaledToFit().frame(maxWidth:.infinity,maxHeight:.infinity)
        }
    }
    var devices:some View {
        VStack(alignment:.leading,spacing:17) {
            HStack(spacing:9) {
                Image(systemName:"circle.hexagongrid.fill").font(.title).foregroundStyle(.blue)
                Text("Sol Next").font(.system(size:20,weight:.semibold,design:.rounded))
            }.padding(.top,39)
            HStack {
                Text("已发现   \(desk.phones.count)").font(.subheadline.bold()).foregroundStyle(.secondary)
                Spacer()
                Button {Task { await desk.scan() }} label:{Image(systemName:"arrow.clockwise")}.buttonStyle(.plain).help("刷新设备")
            }.padding(.top,12)
            ScrollView {
                VStack(spacing:6) {
                    ForEach(desk.phones) { p in
                        Button {desk.choose(p)} label:{
                            HStack(spacing:9) {
                                Image(systemName:"iphone.gen3").font(.title2)
                                VStack(alignment:.leading,spacing:4) {
                                    Text(p.name).fontWeight(.medium).lineLimit(1)
                                    Text("\(p.link) · \(p.id.suffix(6))").font(.caption.monospaced()).foregroundStyle(.secondary)
                                }
                                Spacer(minLength:1)
                                Circle().fill(p.ready ? (desk.isLive(p,.main) ? .blue : Color.green) : .orange).frame(width:7,height:7)
                            }
                            .padding(.horizontal,10).frame(height:58)
                            .background(desk.selection==p.id ? Color.accentColor.opacity(0.15) : Color.clear,in:RoundedRectangle(cornerRadius:10))
                            .contentShape(Rectangle())
                        }.buttonStyle(.plain)
                    }
                }
            }
            Button {network=true} label:{Label("无线连接",systemImage:"wifi").frame(maxWidth:.infinity)}
                .controlSize(.large)
            Divider()
            HStack {
                Text("\(desk.streams.count) 个镜像窗口").foregroundStyle(.secondary)
                Spacer()
                if !desk.streams.isEmpty {Button("全停"){desk.stopAll()}.buttonStyle(.link)}
            }.font(.callout)
        }.padding(.horizontal,15).padding(.bottom,22).frame(width:205).background(.regularMaterial)
    }
    var empty:some View {
        VStack(spacing:16) {
            Image(systemName:"iphone.and.arrow.forward").font(.system(size:44)).foregroundStyle(.blue)
            Text(desk.phones.isEmpty ? "把手机带到桌面上" : "等待设备授权").font(.title.bold())
            Text("使用数据线连接，打开 USB 调试并在手机上允许这台 Mac。\n也可使用 Android 无线调试配对。").multilineTextAlignment(.center).foregroundStyle(.secondary)
            Button("无线连接"){network=true}.controlSize(.large).buttonStyle(.borderedProminent)
        }.frame(maxWidth:.infinity,maxHeight:.infinity)
    }
    func header(_ p:Phone)->some View {
        HStack {
            VStack(alignment:.leading,spacing:4) {
                Text(p.name).font(.system(size:23,weight:.semibold)).lineLimit(1)
                Text("\(p.link)   /   \(p.serial)").font(.callout.monospaced()).foregroundStyle(.secondary).textSelection(.enabled)
            }
            Spacer()
            Button {options=true} label:{Label("偏好",systemImage:"slider.horizontal.3")}.controlSize(.large)
            Button {
                if desk.isLive(p,.main) { desk.stop(desk.token(p,.main)) }
                else { Task {await desk.start(p,.main)} }
            } label:{Label(desk.isLive(p,.main) ? "结束镜像" : "打开镜像",systemImage:desk.isLive(p,.main) ? "stop.fill" : "play.fill")}
                .controlSize(.large).buttonStyle(.borderedProminent).tint(desk.isLive(p,.main) ? .red : .sol)
        }
    }
    func monitor(_ p:Phone)->some View {
        VStack(spacing:12) {
            HStack {
                Text("主屏预览").fontWeight(.semibold)
                Spacer()
                Button {Task {await desk.capture(p)}} label:{Image(systemName:"arrow.clockwise")}.help("刷新预览").buttonStyle(.plain)
            }
            GeometryReader { proxy in
                ZStack {
                    RoundedRectangle(cornerRadius:22).fill(LinearGradient(colors:[Color.ink, Color(red:0.08,green:0.20,blue:0.39)],startPoint:.topLeading,endPoint:.bottomTrailing))
                    if let image=desk.preview {
                        Image(nsImage:image).resizable().scaledToFit().clipShape(RoundedRectangle(cornerRadius:15))
                            .padding(5)
                    } else {
                        VStack(spacing:18) {
                            Image(systemName:"viewfinder").font(.system(size:38,weight:.light))
                            Button("查看当前画面"){Task{await desk.capture(p)}}.buttonStyle(.bordered)
                        }.foregroundStyle(.white)
                    }
                }.frame(width:proxy.size.width,height:proxy.size.height)
            }
            HStack {
                if let time=desk.lastPreview {Text(time,style:.time).monospacedDigit()} else {Text("未读取")}
                Spacer()
                Toggle("定时预览",isOn:$desk.autoPreview).toggleStyle(.switch).controlSize(.mini).disabled(!desk.isLive(p,.main))
            }.font(.caption).foregroundStyle(.secondary)
            HStack {
                if desk.reference==nil {
                    Button { desk.checkpoint() } label: {
                        Label("标记这帧以便核对",systemImage:"bookmark").frame(maxWidth:.infinity)
                    }.disabled(desk.preview==nil)
                } else {
                    Button {Task {await desk.capture(p);if desk.selected==p {comparing=true}}} label:{
                        Label("与现在核对",systemImage:"rectangle.split.2x1").frame(maxWidth:.infinity)
                    }
                    Button {desk.clearCheckpoint()} label:{ Image(systemName:"xmark") }.help("清除标记")
                }
            }
            HStack {
                ForEach([(4,"返回","chevron.left"),(3,"主页","circle"),(187,"最近","square.on.square")],id:\.0) { value in
                    Button {Task{await desk.nav(value.0,phone:p)}} label:{Image(systemName:value.2).frame(maxWidth:.infinity,minHeight:23)}
                        .help(value.1)
                }
            }.disabled(!desk.controllable(p))
        }.modifier(Cell())
    }
    func commands(_ p:Phone)->some View {
        VStack(alignment:.leading,spacing:10) {
            Text("在手机上打开").font(.headline)
            LazyVGrid(columns:[GridItem(.flexible()),GridItem(.flexible())],spacing:7) {
                ForEach(Panel.allCases,id:\.self) { panel in
                    Button {Task {await desk.open(panel,phone:p)}} label:{
                        HStack(spacing:9) {
                            Image(systemName:panel.icon).frame(width:19).foregroundStyle(Color.accentColor)
                            Text(panel.title)
                            Spacer()
                            Image(systemName:"arrow.up.right").font(.caption2).foregroundStyle(.secondary)
                        }.padding(.horizontal,11).frame(height:39).background(Color.blue.opacity(0.065),in:RoundedRectangle(cornerRadius:8))
                            .contentShape(Rectangle())
                    }.buttonStyle(.plain).disabled(desk.navigating)
                }
            }
        }.modifier(Cell())
    }
    func displays(_ p:Phone)->some View {
        VStack(alignment:.leading,spacing:9) {
            HStack {
                Label("虚拟屏  \(desk.screens.count)",systemImage:"rectangle.on.rectangle").font(.headline)
                Spacer()
                if desk.screens.count>1 {
                    Button("并排观察") {
                        Task { await desk.observeGroup(p) }
                    }
                }
                Button("刷新"){Task {await desk.refreshDisplays(p)}}.buttonStyle(.link)
            }
            if desk.screens.isEmpty {
                Text("任务启动虚拟屏后，可在这里单独观察，每屏一个窗口。").foregroundStyle(.secondary).font(.callout)
            }
            ForEach(desk.screens) { screen in
                HStack {
                    Text("屏幕 \(screen.id)").fontWeight(.medium)
                    Spacer()
                    Text("仅查看").font(.caption).foregroundStyle(.secondary)
                    if desk.isLive(p,screen) {
                        Button("停止"){desk.stop(desk.token(p,screen))}
                    } else {
                        Button("观察"){Task {await desk.start(p,screen)}}
                        Button("录制"){save(p,screen)}
                    }
                }
            }
        }.modifier(Cell())
    }
    func controls(_ p:Phone)->some View {
        VStack(alignment:.leading,spacing:13) {
            HStack {
                Text("画质").font(.headline)
                Picker("",selection:Binding(get:{desk.profile.mode},set:{desk.quality($0,p)})) {
                    ForEach(Mode.allCases,id:\.self){Text($0.name).tag($0)}
                }.pickerStyle(.segmented).labelsHidden()
            }
            Text("长边上限 \(desk.profile.mode.edge) px  ·  最高 \(desk.profile.mode.fps) 帧/秒  ·  下次打开生效").font(.caption).foregroundStyle(.secondary)
            HStack {
                Button {save(p,.main)} label:{Label("镜像并录制",systemImage:"record.circle")}.disabled(desk.isLive(p,.main))
                Spacer()
                Text("右键返回 · 中键主页").foregroundStyle(.secondary).font(.caption)
            }
        }.modifier(Cell())
    }
    func save(_ p:Phone,_ screen:Screen) {
        let dialog=NSSavePanel()
        dialog.allowedContentTypes=[.mpeg4Movie]
        dialog.nameFieldStringValue="Sol-Next-\(screen.id)-\(Int(Date().timeIntervalSince1970)).mp4"
        dialog.begin { reply in
            if reply == .OK,let url=dialog.url,p==desk.selected {
                Task {await desk.start(p,screen,record:url.path)}
            }
        }
    }
}

struct Preferences:View {
    @EnvironmentObject var desk:Studio
    @Environment(\.dismiss) var dismiss
    let phone:Phone
    var body:some View {
        VStack(alignment:.leading,spacing:16) {
            Text("镜像偏好").font(.title2.bold())
            Text(phone.name+"  ·  "+phone.serial).foregroundStyle(.secondary)
            Toggle("这台设备重新连接时自动打开镜像",isOn:Binding(get:{desk.auto(phone)},set:{desk.toggleAuto(phone,$0)}))
            Divider()
            Toggle("只看主屏，停用控制",isOn:$desk.profile.readOnly)
            Group {
                Toggle("关掉手机屏幕，继续镜像",isOn:$desk.profile.screenOff)
                Toggle("与此设备同步剪贴板",isOn:$desk.profile.clipboard)
                Toggle("模拟实体键盘（UHID）",isOn:$desk.profile.uhid)
                Toggle("将手机音频转到 Mac",isOn:$desk.profile.sound)
            }.disabled(desk.profile.readOnly)
            Toggle("镜像窗口置顶",isOn:$desk.profile.pin)
            Text("画质和自动连接按设备保存。首次自动打开只观察，虚拟屏始终仅查看。剪贴板仅允许一台设备同步，重连后自动关闭。其他选项在当前选择下重新打开镜像时生效。")
                .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal:false,vertical:true)
            HStack {Spacer();Button("完成"){dismiss()}.keyboardShortcut(.defaultAction)}
        }.padding(24).frame(width:400)
    }
}
struct WifiSheet:View {
    @EnvironmentObject var desk:Studio
    @Environment(\.dismiss) var dismiss
    @State var pair=true
    @State var address=""
    @State var code=""
    var body:some View {
        VStack(alignment:.leading,spacing:14) {
            Text("无线连接").font(.title2.bold())
            Picker("",selection:$pair) {Text("首次配对").tag(true);Text("已配对设备").tag(false)}.pickerStyle(.segmented).labelsHidden()
            Text(pair ? "在手机开发者选项中打开无线调试，选择使用配对码配对设备。" : "使用无线调试主页面上的 IP 地址和端口，连接端口可能与配对端口不同。").fixedSize(horizontal:false,vertical:true)
            TextField("IP 地址和端口",text:$address).textFieldStyle(.roundedBorder)
            if pair {SecureField("6 位配对码",text:$code).textFieldStyle(.roundedBorder)}
            Text(desk.notice).font(.caption).foregroundStyle(.secondary)
            HStack {
                Button("关闭"){code="";dismiss()}.keyboardShortcut(.cancelAction)
                Spacer()
                Button(pair ? "配对" : "连接") {
                    Task {
                        let ok=await desk.wifi(address,pin:pair ? code:nil)
                        code=""
                        if ok { if pair {pair=false;address=""} else { dismiss() } }
                    }
                }.keyboardShortcut(.defaultAction)
            }
        }.padding(24).frame(width:404).disabled(desk.pairing)
    }
}
