[CmdletBinding()]
param(
    [string]$Avd = 'dsh_mobile',
    [string]$AppLocale = 'zh-CN',
    [switch]$Reinstall,
    [string]$DshRoot = (Join-Path $PSScriptRoot '..\..\dsh'),
    [string]$AgentRpRoot = (Join-Path $PSScriptRoot '..\..\dsh-agent-rp')
)

$ErrorActionPreference = 'Stop'

& (Join-Path $PSScriptRoot 'start-agent-rp-dev.ps1') `
    -DshRoot $DshRoot `
    -AgentRpRoot $AgentRpRoot `
    -Avd $Avd `
    -AppLocale $AppLocale `
    -Reinstall:$Reinstall
