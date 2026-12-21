# dev-run-args.ps1 - assemble the java argument file for dev-run.bat / dev-run.sh.
#
# Why this is not done in cmd: cmd variables are capped at 8191 characters.
# mainserver's classpath (module target\classes dirs + the dependency list from
# mvn dependency:build-classpath) is already longer, and the over-long
# assignment fails SILENTLY -- java then receives -cp "" and exits with
# ClassNotFoundException for the main class. PowerShell has no such limit.
#
# Output format (java @argfile): one argument per line, quoted when it needs to
# be. The -cp value stays on a single line -- java does NOT join a quoted
# string that spans lines.
param(
    [Parameter(Mandatory = $true)][string]$RepoRoot,
    [Parameter(Mandatory = $true)][string]$Module,
    [Parameter(Mandatory = $true)][string]$ClasspathFile,
    [Parameter(Mandatory = $true)][string]$ArgFile
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $ClasspathFile)) {
    Write-Error "classpath file not found: $ClasspathFile"
    exit 1
}

# Own module first, then every other compiled module (depth 2 covers tools\*),
# so edited classes win over installed jars of the same modules.
$moduleClasses = [System.Collections.Generic.List[string]]::new()
$moduleClasses.Add((Join-Path $Module 'target\classes'))
foreach ($dir in Get-ChildItem -LiteralPath $RepoRoot -Directory) {
    if ($dir.Name -ieq $Module) { continue }
    if (Test-Path -LiteralPath (Join-Path $dir.FullName 'target\classes')) {
        $moduleClasses.Add((Join-Path $dir.Name 'target\classes'))
    }
    foreach ($sub in Get-ChildItem -LiteralPath $dir.FullName -Directory) {
        if ($sub.Name -ieq $Module) { continue }
        if (Test-Path -LiteralPath (Join-Path $sub.FullName 'target\classes')) {
            $moduleClasses.Add((Join-Path $dir.Name (Join-Path $sub.Name 'target\classes')))
        }
    }
}

$deps = (Get-Content -LiteralPath $ClasspathFile -Raw).Trim()
$classpath = ($moduleClasses -join ';') + ';' + $deps

# Quoted single line: java argfiles treat a quoted string as one argument,
# and an option's value must follow it on the SAME line (-cp on one line and
# the path on the next is read as two separate arguments).
#
# Backslashes are ESCAPED inside argfiles (a \t in a Windows path becomes a
# TAB, \c drops the char), so all paths are written with forward slashes --
# Windows java accepts those everywhere in a classpath.
'-cp "' + $classpath.Replace('\', '/') + '"' | Set-Content -LiteralPath $ArgFile -Encoding ASCII
