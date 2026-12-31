# Checks what Windows will show of the built MSI before anyone installs it: a Start menu shortcut (without one the
# app can't be found in Windows search), the product and launcher named Benchyard, and the upgrade code that makes it
# replace an installed copy in place. Reads the MSI's own tables through Windows Installer; installs nothing.
param([Parameter(Mandatory = $true)][string]$Msi)
$ErrorActionPreference = 'Stop'

$installer = New-Object -ComObject WindowsInstaller.Installer
$db = $installer.GetType().InvokeMember('OpenDatabase', 'InvokeMethod', $null, $installer, @((Resolve-Path $Msi).Path, 0))

function Query([string]$sql) {
    $view = $db.GetType().InvokeMember('OpenView', 'InvokeMethod', $null, $db, @($sql))
    $view.GetType().InvokeMember('Execute', 'InvokeMethod', $null, $view, $null) | Out-Null
    $rows = @()
    while ($true) {
        $rec = $view.GetType().InvokeMember('Fetch', 'InvokeMethod', $null, $view, $null)
        if ($null -eq $rec) { break }
        # Every query here selects one column. The index must be a plain [int]: a pipeline's boxed number makes
        # the COM call fail with DISP_E_TYPEMISMATCH.
        $rows += , @($rec.GetType().InvokeMember('StringData', 'GetProperty', $null, $rec, @([int]1)))
    }
    $view.GetType().InvokeMember('Close', 'InvokeMethod', $null, $view, $null) | Out-Null
    return , $rows
}

function Property([string]$name) {
    $rows = Query "SELECT ``Value`` FROM ``Property`` WHERE ``Property`` = '$name'"
    if ($rows.Count -eq 0) { return $null }
    return $rows[0][0]
}

# MSI file and shortcut names are "SHORT~1|Long name"; the long one is what people see.
function LongName([string]$n) { return ($n -split '\|')[-1] }

$failures = @()
$product = Property 'ProductName'
if ($product -ne 'Benchyard') { $failures += "ProductName is '$product', expected 'Benchyard'" }
$upgrade = Property 'UpgradeCode'
if ("$upgrade".Trim('{', '}') -ne '6f1c7a52-5b0e-4d6a-9a31-0d5f1f7c2b84') { $failures += "UpgradeCode is '$upgrade': upgrades would install side by side" }

$shortcuts = @()
try { $shortcuts = Query 'SELECT `Name` FROM `Shortcut`' } catch { }
# Query returns its rows as one array (so that one row stays an array of rows): loop over it, don't pipe it.
$names = @(foreach ($row in $shortcuts) { LongName $row[0] })
if ($names -notcontains 'Benchyard') { $failures += "No Start menu shortcut named Benchyard (shortcuts: $($names -join ', '))" }

$fileRows = Query 'SELECT `FileName` FROM `File`'
$files = @(foreach ($row in $fileRows) { LongName $row[0] })
if ($files -notcontains 'Benchyard.exe') {
    $exes = @($files | Where-Object { $_ -like '*.exe' })
    $failures += "No Benchyard.exe launcher in the MSI ($($files.Count) files; .exe: $($exes -join ', '))"
}

Write-Output "ProductName: $product"
Write-Output "UpgradeCode: $upgrade"
Write-Output "Shortcuts: $($names -join ', ')"
if ($failures.Count -gt 0) {
    $failures | ForEach-Object { Write-Output "FAIL: $_" }
    exit 1
}
Write-Output 'MSI check passed'
