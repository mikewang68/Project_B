# =============================================================================
# Prepare bn2 Offline Container Build Bundle for scs-web & scs-backend
# Generates a self-contained, SHA256-verified bundle under:
#   SCS/deploy/generated/offline-bundle-<timestamp>/
# Follows: B 项目开发标准流程.md (§1 - §2, §4.2) & 服务器详细技术信息.md (§7, §9.2)
# =============================================================================
[CmdletBinding()]
param(
    [string]$OutputDir = "",
    [string]$PnpmVersion = "10.34.10",
    [string]$SeedPnpmStoreTar = "",
    [string]$SeedM2Tar = "",
    [switch]$SkipFrontendRebuild,
    [switch]$SkipBackendRebuild
)

$ErrorActionPreference = "Stop"
$env:PATHEXT = '.COM;.EXE;.BAT;.CMD;.VBS;.VBE;.JS;.JSE;.WSF;.WSH;.MSC;.CPL'

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ScsRoot = (Resolve-Path (Join-Path $ScriptDir "..\..")).Path
$RepoRoot = (Resolve-Path (Join-Path $ScsRoot "..")).Path
$IamSdkDir = Join-Path $RepoRoot "IAM\context-client"
$FrontendDir = Join-Path $ScsRoot "frontend"
$BackendDir = Join-Path $ScsRoot "backend"

if (-not (Test-Path (Join-Path $IamSdkDir "pom.xml"))) {
    throw "Missing sibling SDK IAM/context-client/pom.xml at $IamSdkDir"
}

$Timestamp = Get-Date -Format "yyyyMMdd-HHmmss"
if ([string]::IsNullOrWhiteSpace($OutputDir)) {
    $OutputDir = Join-Path $ScsRoot "deploy\generated\offline-bundle-$Timestamp"
}
$StageDir = Join-Path $OutputDir "_stage"
$WebOut = Join-Path $OutputDir "scs-web"
$BackendOut = Join-Path $OutputDir "scs-backend"
$K8sOut = Join-Path $OutputDir "k8s"

New-Item -ItemType Directory -Force -Path $OutputDir, $StageDir, $WebOut, $BackendOut, $K8sOut | Out-Null

function Write-Utf8LfFile([string]$Path, [string]$Content) {
    $normalized = $Content -replace "`r`n", "`n"
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, $normalized, $utf8NoBom)
}

function Invoke-Checked([string]$Label, [scriptblock]$Block) {
    Write-Host "==> $Label"
    & $Block
    if ($LASTEXITCODE -ne 0) {
        throw "Step failed ($Label) with exit code $LASTEXITCODE"
    }
}

# -----------------------------------------------------------------------------
# 0. Capture Git version traceability
# -----------------------------------------------------------------------------
Push-Location $RepoRoot
$GitCommit = (git rev-parse HEAD).Trim()
$GitBranch = (git rev-parse --abbrev-ref HEAD).Trim()
$DirtyLines = @(git status --porcelain -- `
    SCS/package.json SCS/pnpm-workspace.yaml SCS/pnpm-lock.yaml `
    SCS/frontend SCS/backend/pom.xml SCS/backend/src SCS/deploy/container IAM/context-client |
    Where-Object { $_ -and ($_ -notmatch '\.md$') })
$GitDirty = ($DirtyLines.Count -gt 0)
Pop-Location
$BuildDateUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")

Write-Host "==> Repo HEAD: $GitCommit (branch=$GitBranch, dirty=$GitDirty)"
Write-Host "==> Bundle output: $OutputDir"

# -----------------------------------------------------------------------------
# 1. Build / Verify scs-web dist (0 source maps) + pnpm v10 linux-x64 offline store
# -----------------------------------------------------------------------------
if (-not $SkipFrontendRebuild) {
    Invoke-Checked "Frontend production build (vue-tsc -b && vite build)" {
        Push-Location $FrontendDir
        try { npm run build } finally { Pop-Location }
    }
}

$DistDir = Join-Path $FrontendDir "dist"
if (-not (Test-Path (Join-Path $DistDir "index.html"))) {
    throw "Frontend dist/index.html missing at $DistDir"
}
$MapFiles = @(Get-ChildItem -Path $DistDir -Recurse -File -Filter "*.map")
if ($MapFiles.Count -gt 0) {
    throw "Source map files found in dist/: $($MapFiles.Count)"
}
$DistFileCount = (Get-ChildItem -Path $DistDir -Recurse -File | Measure-Object).Count
Write-Host "    dist verified: $DistFileCount files, 0 .map files"

# Fetch clean pnpm v10 store matching bn2 (pnpm 10.34.10) + linux-x64 optional binaries
# Run inside an isolated manifest-only workspace so existing SCS/frontend/node_modules is never touched.
$PnpmStoreStage = Join-Path $StageDir "pnpm-store"
$PnpmFetchWs = Join-Path $StageDir "pnpm-fetch-ws"
New-Item -ItemType Directory -Force -Path $PnpmStoreStage, (Join-Path $PnpmFetchWs "frontend") | Out-Null
if (-not [string]::IsNullOrWhiteSpace($SeedPnpmStoreTar) -and (Test-Path $SeedPnpmStoreTar)) {
    Invoke-Checked "Pre-seed pnpm store from $SeedPnpmStoreTar" {
        tar -xzf "$SeedPnpmStoreTar" -C "$PnpmStoreStage"
    }
}
Copy-Item -Path (Join-Path $ScsRoot "package.json"), (Join-Path $ScsRoot "pnpm-lock.yaml") -Destination $PnpmFetchWs
Copy-Item -Path (Join-Path $FrontendDir "package.json") -Destination (Join-Path $PnpmFetchWs "frontend\package.json")

# Declare linux/x64/glibc target architectures in staging workspace only so Windows hosts fetch bn2 native binaries
$WorkspaceYaml = (Get-Content -Raw -Path (Join-Path $ScsRoot "pnpm-workspace.yaml")).TrimEnd() + "`n`nsupportedArchitectures:`n  os:`n    - linux`n  cpu:`n    - x64`n  libc:`n    - glibc`n"
Write-Utf8LfFile (Join-Path $PnpmFetchWs "pnpm-workspace.yaml") $WorkspaceYaml

Invoke-Checked "Fetch isolated pnpm@$PnpmVersion offline store (linux/x64/glibc)" {
    Push-Location $PnpmFetchWs
    try {
        $prevCi = $env:CI
        $env:CI = "true"
        try {
            npx --yes "pnpm@$PnpmVersion" --config.manage-package-manager-versions=false fetch --ignore-scripts --store-dir "$PnpmStoreStage"
        } finally {
            $env:CI = $prevCi
        }
    } finally {
        Pop-Location
    }
}

# Remove host-specific project registry paths from store before packing
Remove-Item -Recurse -Force -ErrorAction SilentlyContinue (Join-Path $PnpmStoreStage "v10\projects")

# Verify linux-x64 native packages were fetched into the pnpm v10 store index
$StoreIndexHits = python -c @"
import glob, json, os, sys
root = sys.argv[1]
need = ['@esbuild/linux-x64', '@rollup/rollup-linux-x64-gnu', '@parcel/watcher-linux-x64-glibc']
found = set()
for p in glob.glob(os.path.join(root, '**', 'index', '**', '*.json'), recursive=True):
    try:
        data = json.load(open(p, 'r', encoding='utf-8'))
        name = data.get('name', '')
        if name in need:
            found.add(name)
    except Exception:
        pass
missing = [n for n in need if n not in found]
print('FOUND=' + ','.join(sorted(found)))
if missing:
    print('MISSING=' + ','.join(missing), file=sys.stderr)
    sys.exit(1)
"@ "$PnpmStoreStage"
if ($LASTEXITCODE -ne 0) {
    throw "Linux x64 native packages missing from pnpm v10 offline store!"
}
Write-Host "    pnpm v10 store linux-x64 check: $StoreIndexHits"

# Stage clean scs-web source archive (no node_modules, no dist, no .env)
$WebSrcStage = Join-Path $StageDir "web-src\SCS"
New-Item -ItemType Directory -Force -Path $WebSrcStage | Out-Null
Copy-Item -Path (Join-Path $ScsRoot "package.json"), (Join-Path $ScsRoot "pnpm-workspace.yaml"), (Join-Path $ScsRoot "pnpm-lock.yaml") -Destination $WebSrcStage
robocopy $FrontendDir (Join-Path $WebSrcStage "frontend") /E /XD node_modules dist .cache .vite coverage /XF .env .env.* *.log *.map /NFL /NDL /NJH /NJS /NC /NS | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy frontend failed with $LASTEXITCODE" }
$global:LASTEXITCODE = 0

$WebContainerStage = Join-Path $WebSrcStage "deploy\container\scs-web"
New-Item -ItemType Directory -Force -Path $WebContainerStage | Out-Null
Copy-Item -Path (Join-Path $ScriptDir "scs-web\*") -Destination $WebContainerStage -Recurse -Force

Invoke-Checked "Pack scs-web-source.tar.gz" {
    tar -czf (Join-Path $WebOut "scs-web-source.tar.gz") -C (Join-Path $StageDir "web-src") SCS
}
Invoke-Checked "Pack scs-web-pnpm-store-linux-x64.tar.gz" {
    tar -czf (Join-Path $WebOut "scs-web-pnpm-store-linux-x64.tar.gz") -C $PnpmStoreStage .
}
Invoke-Checked "Pack scs-web-dist.tar.gz" {
    tar -czf (Join-Path $WebOut "scs-web-dist.tar.gz") -C $DistDir .
}
Copy-Item -Path (Join-Path $ScriptDir "scs-web\*") -Destination $WebOut -Recurse -Force

# -----------------------------------------------------------------------------
# 2. Populate clean isolated Maven offline repo (ZERO RocketMQ) + verify offline build
# -----------------------------------------------------------------------------
$M2Stage = Join-Path $StageDir "m2\repository"
New-Item -ItemType Directory -Force -Path $M2Stage | Out-Null
if (-not [string]::IsNullOrWhiteSpace($SeedM2Tar) -and (Test-Path $SeedM2Tar)) {
    Invoke-Checked "Pre-seed isolated Maven offline repo from $SeedM2Tar" {
        tar -xzf "$SeedM2Tar" -C (Join-Path $StageDir "m2")
    }
}

# Use local ~/.m2/repository as a fast read-only seed repo (with Maven Central fallback)
# so only the exact dependency + plugin closure of IAM/context-client + SCS/backend enters $M2Stage.
$HostM2 = (Join-Path $env:USERPROFILE ".m2\repository") -replace '\\', '/'
$SeedSettings = Join-Path $StageDir "m2-seed-settings.xml"
$SeedSettingsXml = @"
<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
  <profiles>
    <profile>
      <id>local-seed</id>
      <repositories>
        <repository>
          <id>host-m2-seed</id>
          <url>file:///$HostM2</url>
          <releases><enabled>true</enabled></releases>
          <snapshots><enabled>false</enabled></snapshots>
        </repository>
        <repository>
          <id>central</id>
          <url>https://repo.maven.apache.org/maven2</url>
          <releases><enabled>true</enabled></releases>
          <snapshots><enabled>false</enabled></snapshots>
        </repository>
      </repositories>
      <pluginRepositories>
        <pluginRepository>
          <id>host-m2-plugin-seed</id>
          <url>file:///$HostM2</url>
          <releases><enabled>true</enabled></releases>
          <snapshots><enabled>false</enabled></snapshots>
        </pluginRepository>
        <pluginRepository>
          <id>central</id>
          <url>https://repo.maven.apache.org/maven2</url>
          <releases><enabled>true</enabled></releases>
          <snapshots><enabled>false</enabled></snapshots>
        </pluginRepository>
      </pluginRepositories>
    </profile>
  </profiles>
  <activeProfiles>
    <activeProfile>local-seed</activeProfile>
  </activeProfiles>
</settings>
"@
Write-Utf8LfFile $SeedSettings $SeedSettingsXml

Invoke-Checked "Install IAM/context-client into isolated Maven offline repo" {
    mvn -B -s "$SeedSettings" "-Dmaven.repo.local=$M2Stage" -f (Join-Path $IamSdkDir "pom.xml") clean install -DskipTests
}
Invoke-Checked "Populate SCS/backend dependencies, plugins & JUnit platform into isolated Maven repo" {
    mvn -B -s "$SeedSettings" "-Dmaven.repo.local=$M2Stage" -f (Join-Path $BackendDir "pom.xml") dependency:go-offline dependency:tree
}
if (-not $SkipBackendRebuild) {
    Invoke-Checked "Populate test runner & build JAR into isolated Maven repo" {
        mvn -B -s "$SeedSettings" "-Dmaven.repo.local=$M2Stage" -f (Join-Path $BackendDir "pom.xml") clean package "-Dtest=PublicInboxIdempotencyTest"
    }
} else {
    Invoke-Checked "Populate test runner & compile into isolated Maven repo" {
        mvn -B -s "$SeedSettings" "-Dmaven.repo.local=$M2Stage" -f (Join-Path $BackendDir "pom.xml") test "-Dtest=PublicInboxIdempotencyTest"
    }
}

# Remove _remote.repositories resolver metadata BEFORE strict offline verification
Get-ChildItem -Path $M2Stage -Recurse -File -Filter "_remote.repositories" | Remove-Item -Force

Invoke-Checked "Strict offline (-o) verification: IAM/context-client + SCS/backend dependency:tree + test" {
    mvn -B -o "-Dmaven.repo.local=$M2Stage" -f (Join-Path $IamSdkDir "pom.xml") install -DskipTests
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    mvn -B -o "-Dmaven.repo.local=$M2Stage" -f (Join-Path $BackendDir "pom.xml") dependency:tree test "-Dtest=PublicInboxIdempotencyTest"
}

# Clean any _remote.repositories written during verification
Get-ChildItem -Path $M2Stage -Recurse -File -Filter "_remote.repositories" | Remove-Item -Force

# Hard gate: ZERO RocketMQ artifacts anywhere in isolated Maven repo
$M2RocketHits = @(Get-ChildItem -Path $M2Stage -Recurse | Where-Object { $_.FullName -match "rocketmq" })
if ($M2RocketHits.Count -gt 0) {
    throw "RocketMQ residue found in isolated Maven repo: $($M2RocketHits.Count) entries"
}
Write-Host "    Isolated Maven repo verified: 0 RocketMQ entries"

# Hard gate: verify JAR exists & contains 0 RocketMQ entries
$JarPath = Join-Path $BackendDir "target\safety-gate-service.jar"
if (-not (Test-Path $JarPath)) {
    throw "Executable JAR missing at $JarPath"
}
Invoke-Checked "Audit safety-gate-service.jar for zero RocketMQ entries" {
    python -c @"
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], 'r') as zf:
    names = zf.namelist()
    assert any(n.startswith('BOOT-INF/classes/') for n in names), 'Not a Spring Boot JAR'
    hits = [n for n in names if 'rocketmq' in n.lower()]
    assert not hits, f'RocketMQ entries found: {hits[:10]}'
    libs = [n for n in names if n.startswith('BOOT-INF/lib/') and n.endswith('.jar')]
    print(f'    JAR audit PASS: {len(libs)} BOOT-INF/lib jars, 0 RocketMQ entries')
"@ "$JarPath"
}

# Stage clean scs-backend source archive (IAM/context-client + SCS/backend, no target/)
$BackendSrcStage = Join-Path $StageDir "backend-src"
New-Item -ItemType Directory -Force -Path (Join-Path $BackendSrcStage "IAM\context-client"), (Join-Path $BackendSrcStage "SCS\backend"), (Join-Path $BackendSrcStage "SCS\deploy\container\scs-backend") | Out-Null
robocopy $IamSdkDir (Join-Path $BackendSrcStage "IAM\context-client") /E /XD target .idea /XF *.log /NFL /NDL /NJH /NJS /NC /NS | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy IAM/context-client failed with $LASTEXITCODE" }
robocopy $BackendDir (Join-Path $BackendSrcStage "SCS\backend") /E /XD target .idea /XF .env .env.* *.log *.jar /NFL /NDL /NJH /NJS /NC /NS | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy SCS/backend failed with $LASTEXITCODE" }
$global:LASTEXITCODE = 0
Copy-Item -Path (Join-Path $ScriptDir "scs-backend\*") -Destination (Join-Path $BackendSrcStage "SCS\deploy\container\scs-backend") -Recurse -Force

Invoke-Checked "Pack scs-backend-source.tar.gz" {
    tar -czf (Join-Path $BackendOut "scs-backend-source.tar.gz") -C $BackendSrcStage IAM SCS
}
Invoke-Checked "Pack scs-backend-m2-repo.tar.gz" {
    tar -czf (Join-Path $BackendOut "scs-backend-m2-repo.tar.gz") -C (Join-Path $StageDir "m2") repository
}
Copy-Item -Path $JarPath -Destination (Join-Path $BackendOut "safety-gate-service.jar") -Force
Copy-Item -Path (Join-Path $ScriptDir "scs-backend\*") -Destination $BackendOut -Recurse -Force

# Copy K8s templates & verify helper
Copy-Item -Path (Join-Path $ScriptDir "k8s\*") -Destination $K8sOut -Recurse -Force

# Clean staging scratch before hashing bundle (use \\?\ prefix via python to handle >260-char pnpm paths on Windows)
python -c "import os, shutil, stat, sys
p = os.path.abspath(sys.argv[1])
lp = p if p.startswith('\\\\?\\') else '\\\\?\\' + p
def onerror(fn, path, exc):
    try:
        os.chmod(path, stat.S_IWRITE)
        fn(path)
    except Exception:
        pass
if os.path.exists(lp):
    shutil.rmtree(lp, onerror=onerror)
" "$StageDir"

# -----------------------------------------------------------------------------
# 3. Write BN2-RUNBOOK.md, MANIFEST.json, and SHA256SUMS (Unix LF)
# -----------------------------------------------------------------------------
$Runbook = @"
# SCS bn2 离线镜像构建操作手册

本离线包按《B 项目开发标准流程》与《服务器详细技术信息》生成，供普通账号在 \`bn2\`（\`192.168.101.42\`，\`linux/amd64\`）上完全离线构建、自测并导出 OCI 镜像（无需 \`sudo\`）。

## 1. 上传到 bn2 并校验完整性

\`\`\`bash
# 在本地上传到 bn2 独立构建目录
scp -r <本目录> <bn2账号>@192.168.101.42:~/scs-build-${Timestamp}

# 登录 bn2（SSH 22 端口）校验所有材料 SHA-256
cd ~/scs-build-${Timestamp}
sha256sum -c SHA256SUMS
chmod +x scs-web/build-scs-web.sh scs-backend/build-scs-backend.sh k8s/verify-scs-cluster.sh
\`\`\`

## 2. 构建并自测 scs-web（linux/amd64，端口 8080）

方式 A（推荐，复用 WMS 同款已核验 Nginx 运行层，\`FROM scratch\`）：

\`\`\`bash
bash scs-web/build-scs-web.sh \\
  --source-tar scs-web/scs-web-source.tar.gz \\
  --store-tar scs-web/scs-web-pnpm-store-linux-x64.tar.gz \\
  --runtime-layer ~/.cache/bpoc-release-20261217/0ce0477e63f631b980e0350f8f4d74feec81308d93127e0651e3470f9ad923c3 \\
  --git-commit ${GitCommit}
\`\`\`

方式 B（若 bn2 本地 Podman 已拉取/加载现用 \`scs-web\` 或 Nginx 基础镜像）：

\`\`\`bash
bash scs-web/build-scs-web.sh \\
  --source-tar scs-web/scs-web-source.tar.gz \\
  --store-tar scs-web/scs-web-pnpm-store-linux-x64.tar.gz \\
  --base-image harbor.bpoc.internal/bpoc/scs-web@sha256:<本地已有完整摘要> \\
  --git-commit ${GitCommit}
\`\`\`

## 3. 构建并自测 scs 后端（linux/amd64，端口 18082，零 RocketMQ 门禁）

方式 A（bn2 已安装 Java 17 + Maven 3.9，源码离线全量编译与单测）：

\`\`\`bash
bash scs-backend/build-scs-backend.sh \\
  --source-tar scs-backend/scs-backend-source.tar.gz \\
  --m2-tar scs-backend/scs-backend-m2-repo.tar.gz \\
  --base-image <bn2本地已核验Java17镜像> \\
  --git-commit ${GitCommit}
\`\`\`

方式 B（若 bn2 未安装 Maven/JDK，直接使用随包校验通过的 \`safety-gate-service.jar\`，脚本仍会执行零 RocketMQ JAR 审计与容器回环自测）：

\`\`\`bash
bash scs-backend/build-scs-backend.sh \\
  --prebuilt-jar scs-backend/safety-gate-service.jar \\
  --base-image <bn2本地已核验Java17镜像> \\
  --git-commit ${GitCommit}
\`\`\`

## 4. 核对导出产物与回退基线

- 两次构建分别在各自工作目录的 \`out/oci/\` 和 \`out/receipt.json\` 输出 OCI 镜像与完整清单摘要、\`release-<前16位>\` 标签。
- Harbor 入库须在获授权的写入窗口按 \`receipt.json\` 上传并回读核对摘要；入库前用 \`k8s/verify-scs-cluster.sh <readonly-kubeconfig>\` 记录现有 \`scs-web\` 完整镜像摘要作为回退基线。
"@
Write-Utf8LfFile (Join-Path $OutputDir "BN2-RUNBOOK.md") $Runbook

# Collect hashes of all files in OutputDir (excluding MANIFEST.json and SHA256SUMS)
$BundleFiles = Get-ChildItem -Path $OutputDir -Recurse -File |
    Where-Object { $_.Name -notin @("SHA256SUMS", "MANIFEST.json") } |
    Sort-Object FullName

$ShaLines = New-Object System.Collections.Generic.List[string]
$FileRecords = New-Object System.Collections.Generic.List[object]

foreach ($f in $BundleFiles) {
    $rel = $f.FullName.Substring($OutputDir.Length + 1).Replace('\', '/')
    $hash = (Get-FileHash -Path $f.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    $ShaLines.Add("$hash  $rel")
    $FileRecords.Add([ordered]@{
        path = $rel
        size = $f.Length
        sha256 = $hash
    })
}

$ManifestObj = [ordered]@{
    schemaVersion = "1.0"
    generatedAtUtc = $BuildDateUtc
    repository = "Project_B"
    gitBranch = $GitBranch
    gitBaseCommit = $GitCommit
    gitWorkingTreeDirty = $GitDirty
    gitCommitReminder = $(if ($GitDirty) { "Working tree has uncommitted local changes (e.g., RocketMQ removal / PSMS integration). Commit & push to Git/Gitea and regenerate bundle before formal Harbor release." } else { "Clean commit." })
    targetBuildHost = "bn2 (192.168.101.42, openEuler 24.03 LTS SP3, linux/amd64)"
    toolchains = [ordered]@{
        pnpmOfflineStoreVersion = $PnpmVersion
        javaTargetVersion = "17"
    }
    verification = [ordered]@{
        frontendDistFileCount = $DistFileCount
        frontendSourceMapCount = 0
        backendIsolatedM2RocketmqCount = 0
        backendJarRocketmqCount = 0
    }
    files = $FileRecords
}
Write-Utf8LfFile (Join-Path $OutputDir "MANIFEST.json") ($ManifestObj | ConvertTo-Json -Depth 6)

# Add MANIFEST.json to SHA256SUMS as well
$ManifestHash = (Get-FileHash -Path (Join-Path $OutputDir "MANIFEST.json") -Algorithm SHA256).Hash.ToLowerInvariant()
$ShaLines.Add("$ManifestHash  MANIFEST.json")
Write-Utf8LfFile (Join-Path $OutputDir "SHA256SUMS") (($ShaLines -join "`n") + "`n")

Write-Host ""
Write-Host "==> Offline build bundle created successfully:"
Write-Host "    $OutputDir"
Write-Host "    Total files hashed: $($ShaLines.Count)"
