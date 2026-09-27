$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$required = @(
    'AGENTS.md',
    'README.md',
    'PRODUCT.md',
    'DESIGN.md',
    'design-system/hr运维工作台/MASTER.md',
    'docs/README.md',
    'docs/01-development-baseline.md',
    'docs/02-information-architecture-and-navigation.md',
    'docs/03-page-and-feature-specification.md',
    'docs/04-capability-security-state-and-audit.md',
    'docs/architecture/05-technical-architecture.md',
    'docs/06-test-and-visual-acceptance.md',
    'docs/07-development-plan.md',
    'docs/08-open-decisions-and-technical-spikes.md',
    'docs/ui/page-layout-blueprints.md',
    'docs/ui/ui-ux-pro-max-research.md'
)

$failures = New-Object System.Collections.Generic.List[string]

foreach ($relative in $required) {
    $path = Join-Path $root $relative
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        $failures.Add("缺少文件: $relative")
    }
}

$markdownFiles = $required |
    Where-Object { $_ -like '*.md' } |
    ForEach-Object { Join-Path $root $_ }

$linkPattern = [regex]'\[[^\]]+\]\(([^)]+)\)'
foreach ($file in $markdownFiles) {
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) {
        continue
    }

    $content = Get-Content -LiteralPath $file -Raw -Encoding UTF8
    foreach ($match in $linkPattern.Matches($content)) {
        $target = $match.Groups[1].Value
        if ($target -match '^(https?://|#|mailto:)') {
            continue
        }

        $pathOnly = $target.Split('#')[0]
        $resolved = Join-Path (Split-Path -Parent $file) $pathOnly
        if (-not (Test-Path -LiteralPath $resolved)) {
            $relativeFile = $file.Substring($root.Length + 1)
            $failures.Add("失效链接: $relativeFile -> $target")
        }
    }
}

$requiredText = @{
    'PRODUCT.md' = @('Linux + JDK 1.8', '一套工作台绑定一套 HR 应用', '二级密码')
    'DESIGN.md' = @('Operate', '加载、空数据、错误、权限不足', 'critique', 'layout', 'typeset', 'polish')
    'docs/03-page-and-feature-specification.md' = @('过去 60 秒', '下载 DMP', 'FLUSHDB', '命令行终端', '文件传输')
    'docs/06-test-and-visual-acceptance.md' = @('1440x900', '1280x720', '1024x768', '未完成视觉验收')
}

foreach ($entry in $requiredText.GetEnumerator()) {
    $content = Get-Content -LiteralPath (Join-Path $root $entry.Key) -Raw -Encoding UTF8
    foreach ($needle in $entry.Value) {
        if (-not $content.Contains($needle)) {
            $failures.Add("缺少关键基线: $($entry.Key) -> $needle")
        }
    }
}

$master = Get-Content -LiteralPath (Join-Path $root 'design-system/hr运维工作台/MASTER.md') -Raw -Encoding UTF8
foreach ($forbidden in @('#020617', 'Contact Sales', '@import url(', 'border-radius: 16px')) {
    if ($master.Contains($forbidden)) {
        $failures.Add("设计系统残留禁用方案: $forbidden")
    }
}

if ($failures.Count -gt 0) {
    $failures | ForEach-Object { Write-Error $_ }
    exit 1
}

$totalLines = 0
foreach ($file in $markdownFiles) {
    $totalLines += (Get-Content -LiteralPath $file -Encoding UTF8).Count
}

Write-Output "PASS: $($required.Count) 个基线文件存在，Markdown 相对链接有效，关键决策与设计禁用项检查通过。"
Write-Output "Documentation lines checked: $totalLines"
