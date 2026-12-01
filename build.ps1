param(
    [string]$ServerJar = 'D:\Games\Hytale\install\release\package\game\latest\Server\HytaleServer.jar'
)

$ErrorActionPreference = 'Stop'
$source = Join-Path $PSScriptRoot 'src'
$output = Join-Path $PSScriptRoot 'build'
$staging = Join-Path ([IO.Path]::GetTempPath()) ('hytale-trash-slots-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $staging | Out-Null
try {
    Copy-Item -Path (Join-Path $source 'resources\*') -Destination $staging -Recurse
    $icons = Join-Path $staging 'Common\Icons\ItemsGenerated'
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'TrashSlot.png') -Destination (Join-Path $icons 'TrashSlots_Trash.png')
    $javaFiles = @(Get-ChildItem -LiteralPath (Join-Path $source 'java') -Recurse -Filter '*.java' -File)
    & javac --release 25 -encoding UTF-8 -classpath (Resolve-Path -LiteralPath $ServerJar) -d $staging @($javaFiles.FullName)
    if ($LASTEXITCODE -ne 0) { throw 'Compilation failed.' }

    New-Item -ItemType Directory -Path $output -Force | Out-Null
    $package = Join-Path $output 'TrashSlots.jar'
    & jar --create --file $package -C $staging .
    if ($LASTEXITCODE -ne 0) { throw 'Packaging failed.' }
    Get-Item -LiteralPath $package
} finally {
    $path = (Resolve-Path -LiteralPath $staging).Path
    $tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\') + '\'
    if ($path.StartsWith($tempRoot + 'hytale-trash-slots-', [StringComparison]::OrdinalIgnoreCase)) {
        Remove-Item -LiteralPath $path -Recurse -Force
    }
}
