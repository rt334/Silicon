param()
$ErrorActionPreference = "Continue"
# 固化检查：对齐 a0.11.17.x 当前代码锚点（推送核心优先/输入料静态保护/电力硬门控+探测/计费平滑/同窗统计/路径过滤）
$hub     = "src/silicon/world/blocks/distribution/ItemTransferHub.java"
$routing = "src/silicon/world/blocks/distribution/HubRouting.java"
$text    = Get-Content $hub -Raw -Encoding UTF8
$route   = Get-Content $routing -Raw -Encoding UTF8
function ok([bool]$c,[string]$m){ if($c){ Write-Host "PASS $m" -ForegroundColor Green; return 1 } else { Write-Host "FAIL $m" -ForegroundColor Red; return 0 } }
$pass=0; $total=30
$pass += ok ($text.Contains("HubRouting.isFactory(b)")) "isFactory 委托 HubRouting"
$pass += ok ($route.Contains("Reconstructor.ReconstructorBuild")) "isFactory 含重构工厂"
$pass += ok (-not $route.Contains("if (other.items != null) return true")) "白名单无『有物品栏即连』泛化"
$pass += ok ($text.Contains("producer.block.consumesItem(item))")) "推送输入料保护门（静态配方判定）"
$pass += ok ($text.Contains("ammoTypes.get(b).damage")) "炮台伤害优先"
$pass += ok ($text.Contains("blocked = false")) "push 堵线触发"
$pass += ok ($text.Contains("coreHasRoomFor(core, item)")) "核心余量按真实容量（storageCapacity，防焚烧）"
$pass += ok ($text.Contains("directTransfer(producer, core, item, 10);")) "矿机/工厂产物核心未满即推"
$pass += ok ($text.Contains("item.id >= consumer.items.length()")) "越界防护"
$pass += ok ($text.Contains("power.status < POWER_OK")) "电力硬门控（不足完全停止）"
$pass += ok ($text.Contains("STARVE_COOLDOWN_TICKS") -and $text.Contains("probing = true")) "欠压冷却+供电探测恢复"
$pass += ok ($text.Contains("timer(0, 10)")) "调度节流 6Hz"
$pass += ok ($text.Contains("private void chargeOne(")) "chargeOne 单跳计费"
$pass += ok ($text.Contains("transferCount += transferCountNext") -and $text.Contains("smoothBuf[smoothIdx] += powerConsumedNext")) "延迟计费/计数帧首并入（计数累加语义）"
$pass += ok ($text.Contains("smoothSum() / SMOOTH_TICKS")) "瞬时请求平滑（摊平批量突发）"
$pass += ok ($text.Contains("powerSecondWindow.add(actualPower)")) "耗电按秒(60t窗口)/速率10s窗口统计"
$pass += ok ($route.Contains("linkedCore != null")) "核心旁已合并仓库排除（linkedCore 判据）"
$pass += ok ($text.Contains("write.i(network.id)") -and $text.Contains("revision < 1")) "存档序列化 v1"
$pass += ok ($text.Contains("寻找其它中枢直连的仓库")) "核心满回退仓库跨网 BFS"
$pass += ok ($text.Contains("world.isGenerating()")) "加载期防误删链接"
$pass += ok ($text.Contains("bfsInit")) "BFS 池化复用"
$pass += ok ([regex]::Matches($text, "!relayable\(").Count -ge 6) "BFS 路径过滤欠压/禁用中枢"
$pass += ok ($text.Contains("!relayable(srcHub)") -and $text.Contains("!relayable(dstHub)")) "端点归属枢可中转校验"
$pass += ok ($text.Contains("b == producer) continue")) "仓库落点自排除（防自投自收）"
$pass += ok ($text.Contains("isProducer(b) && !b.block.consumesItem(item)")) "供源仅产出物——不抽工厂输入料"
$pass += ok (-not $text.Contains("isInputStockOfFactory")) "无兜底动用工厂输入库存（pass3 已删）"
$pass += ok ($text.Contains("public static final Color hubLinkColor")) "中枢间粉色连线常量（ff88dd）"
$pass += ok ([regex]::Matches($text, "lineColorFor\(").Count -ge 3) "连线颜色按目标类型三处共用（常驻/预览/规划虚线）"
$pass += ok ($text.Contains("cur == b") -and $text.Contains("nb == b")) "同网判定含跨枢中枢本身（紫色不漏判）"
$pass += ok ([regex]::Matches($text, "Pal\.reactorPurple").Count -ge 2) "网络内紫色标记（单击+放置预览两处）"
Write-Host "--- $pass/$total ---" -ForegroundColor Cyan
if($pass -ne $total){ exit 1 }
# 编译（JDK17：build-tools 34 d8 需要）
# 不再把 JAVA_HOME 写死成某台机器的私用路径（原为 C:\Users\56308\.jdks\jbr-17.0.7）：
# 先沿用已设置的值，未设或无效时从 PATH 里的 java 反推，两处都拿不到就让 gradlew 自行报错。
if(-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))){
  $javaCmd = Get-Command java -ErrorAction SilentlyContinue
  if($javaCmd){ $env:JAVA_HOME = Split-Path (Split-Path $javaCmd.Source) }
}
if($env:JAVA_HOME){ $env:Path = "$env:JAVA_HOME\bin;$env:Path" }
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
& ".\gradlew.bat" deploy --console=plain | Out-Null
if($LASTEXITCODE -ne 0){ Write-Host "BUILD FAIL" -ForegroundColor Red; Pop-Location; exit 1 }
Write-Host "BUILD SUCCESS" -ForegroundColor Green

# 取 deploy 产物：命名是 Silicon-<modVersion>-<gameVersion>.jar，游戏版本会随适配升级。
# 原实现写死 "Silicon-*-v159.7.jar"——项目早已适配 v160.5，这个模式永远匹配不到，
# 脚本会在 Copy-Item 处直接抛错。改为按目录取最新 jar 并排除中间产物。
$jar = Get-ChildItem "build/libs" -Filter "*.jar" -ErrorAction SilentlyContinue |
       Where-Object { $_.Name -notmatch 'Desktop|Android' } |
       Sort-Object LastWriteTime -Descending | Select-Object -First 1
if(-not $jar){
  Write-Host "找不到 deploy 产物（build/libs/*.jar，已排除 Desktop/Android）" -ForegroundColor Red
  Pop-Location; exit 1
}
Copy-Item $jar.FullName "Silicon.mod.jar" -Force
Write-Host "已部署 Silicon.mod.jar ($((Get-Item 'Silicon.mod.jar').Length) bytes)"

# 部署目标：默认数据目录 + （可选）MINDUSTRY_DATA_DIR 指向的热重载数据目录。
# 不再硬编码 D:\Games\Mindustry-HotReload\...，换机器/换盘只需设环境变量。
$targets = @((Join-Path $env:APPDATA "Mindustry\mods"))
if($env:MINDUSTRY_DATA_DIR){ $targets += (Join-Path $env:MINDUSTRY_DATA_DIR "mods") }
foreach ($dir in $targets) {
  if (-not (Test-Path $dir)) { Write-Host "跳过不存在的模组目录: $dir" -ForegroundColor Yellow; continue }
  $cur = Join-Path $dir 'Silicon.jar'
  # 覆盖前先备份：否则一旦构建/部署有问题，坏包已经顶替了能用的那个，且没有回滚点。
  if(Test-Path $cur){
    $bak = Join-Path $dir ("Silicon.jar.bak-" + (Get-Date -Format "MMdd-HHmm"))
    Copy-Item $cur $bak -Force
    Write-Host "已备份 -> $(Split-Path $bak -Leaf)" -ForegroundColor DarkGray
  }
  # 只清同名主包防同模组双载；历史备份（Silicon.jar.bak-*）不动
  Get-ChildItem $dir -Filter 'Silicon*.jar' | Where-Object { $_.Name -notmatch '\.bak' } | Remove-Item -Force
  Copy-Item $jar.FullName $cur -Force
  # 校验同步后 jar 内的版本号，防止旧包滞留
  $vtmp = Join-Path $env:TEMP ("si-ver-check-" + [guid]::NewGuid().ToString("N").Substring(0,8))
  New-Item -ItemType Directory -Force $vtmp | Out-Null
  Push-Location $vtmp
  jar xf $cur mod.hjson
  $ver = (Select-String -Path (Join-Path $vtmp 'mod.hjson') -Pattern '^version:').Line.Trim()
  Pop-Location
  Remove-Item $vtmp -Recurse -Force -ErrorAction SilentlyContinue
  Write-Host "已同步 $dir\Silicon.jar ($ver, $((Get-Item $cur).Length) bytes)" -ForegroundColor Green
}
Pop-Location
