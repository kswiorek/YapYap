# Fails unless the installer empties the path of every folder it would delete whole, always and before it deletes
# (installer/main.wxs says why).
param([Parameter(Mandatory)][string]$Installer)
$ErrorActionPreference = 'Stop'
function Invoke-Com($target, $name, $kind, $arguments) { $target.GetType().InvokeMember($name, $kind, $null, $target, $arguments) }
$windowsInstaller = New-Object -ComObject WindowsInstaller.Installer
$database = Invoke-Com $windowsInstaller 'OpenDatabase' 'InvokeMethod' @($Installer, 0)

# The first column of each row that $query finds.
function Read-Column($query) {
    $view = Invoke-Com $database 'OpenView' 'InvokeMethod' @($query)
    Invoke-Com $view 'Execute' 'InvokeMethod' $null | Out-Null
    while ($row = Invoke-Com $view 'Fetch' 'InvokeMethod' $null) { Invoke-Com $row 'StringData' 'GetProperty' ([object[]]@(1)) }
}
function Read-Order($action) {
    $order = Read-Column "SELECT ``Sequence`` FROM ``InstallExecuteSequence`` WHERE ``Action`` = '$action'"
    if (-not $order) { throw "$Installer has no action $action" }
    [int]$order
}

$emptied = 'YapYapDeleteNoFolder'
$property = Read-Column "SELECT ``Source`` FROM ``CustomAction`` WHERE ``Action`` = '$emptied'"
$value = Read-Column "SELECT ``Target`` FROM ``CustomAction`` WHERE ``Action`` = '$emptied'"
$condition = Read-Column "SELECT ``Condition`` FROM ``InstallExecuteSequence`` WHERE ``Action`` = '$emptied'"
if ($value -or $condition) { throw "$emptied sets '$value' on the condition '$condition'" }
foreach ($folder in @(Read-Column 'SELECT `Property` FROM `WixRemoveFolderEx`')) {
    if ($folder -ne $property) { throw "$Installer deletes the folder in $folder, which nothing empties" }
}
$order = Read-Order $emptied
if ($order -le (Read-Order 'AppSearch') -or $order -ge (Read-Order 'WixRemoveFoldersEx')) { throw "$emptied runs at the wrong time" }
