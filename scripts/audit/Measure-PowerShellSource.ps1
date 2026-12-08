# 文件职责：用PowerShell正式词法器统计脚本代码行，保留字符串内容并排除注释和空行。
param([Parameter(Mandatory = $true)][string]$Manifest)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$files = [IO.File]::ReadAllText($Manifest, [Text.Encoding]::UTF8) | ConvertFrom-Json
$rows = foreach ($file in $files) {
    $tokens = $null
    $parseErrors = $null
    $null = [System.Management.Automation.Language.Parser]::ParseFile($file, [ref]$tokens, [ref]$parseErrors)
    if ($parseErrors.Count -ne 0) { throw "脚本语法错误 $file $parseErrors" }
    $lines = [Collections.Generic.HashSet[int]]::new()
    foreach ($token in $tokens) {
        if ($token.Kind -in @('Comment', 'NewLine', 'EndOfInput', 'LineContinuation')) { continue }
        for ($line = $token.Extent.StartLineNumber; $line -le $token.Extent.EndLineNumber; $line++) {
            $null = $lines.Add($line)
        }
    }
    [pscustomobject]@{ path = $file; code_lines = $lines.Count }
}
ConvertTo-Json -InputObject @($rows) -Compress
