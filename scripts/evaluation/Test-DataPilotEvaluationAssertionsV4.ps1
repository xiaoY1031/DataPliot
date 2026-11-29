[CmdletBinding()]
param()

# 针对「金额列消歧」修复的新增单元测试（V4）：
#   currency 列在存在多个候选表头时，利用 assertion 的 currencyUnit 选择正确表头：
#   - currencyUnit = "yuan" 优先「（元）」列
#   - currencyUnit = "cent" 优先「（分）」列
#   - 表头无单位标注 / 单位标注冲突 → 返回清晰诊断，不猜测
#   - 非 currency 列歧义行为不受影响

$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot "DataPilotEvaluation.Assertions.ps1")

function Assert-Synthetic {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        [Parameter(Mandatory = $true)]$Assertion,
        [Parameter(Mandatory = $true)][string]$Answer,
        [Parameter(Mandatory = $true)][string]$ExpectedStatus,
        [string]$ReasonContains = ''
    )
    $result = @(Invoke-DataPilotAssertions -Answer $Answer -Assertions @($Assertion)) | Select-Object -First 1
    $passed = $result.status -eq $ExpectedStatus
    if ($passed -and $ReasonContains -ne '') {
        if ([string]$result.failureReason -notlike "*$ReasonContains*") { $passed = $false }
    }
    [PSCustomObject]@{
        name = $Name
        status = $result.status
        expected = $ExpectedStatus
        reasonContains = $ReasonContains
        passed = $passed
        failureReason = $result.failureReason
    }
}

function New-CurrencyAssertion {
    param([string]$Id, [string]$CurrencyUnit, [double]$ExpectedAmount)
    [PSCustomObject]@{
        assertionId = $Id
        type = 'tabularRows'
        description = '金额列消歧。'
        keyColumns = @('用户 ID')
        columns = @(
            [PSCustomObject]@{ name = '用户 ID'; valueType = 'integer' }
            [PSCustomObject]@{ name = '支付金额'; valueType = 'currency'; currencyUnit = $CurrencyUnit }
        )
        expectedRows = @([PSCustomObject]@{ '用户 ID' = 10; '支付金额' = $ExpectedAmount })
        mode = 'exact'
        expectedRowCount = 1
    }
}

# ---- yuan 消歧：分/元并存，应选「元」列 ----
$yuanAnswer = @"
| 用户 ID | 支付金额（分） | 支付金额（元） |
| --- | --- | --- |
| 10 | 29800 | 298.00 |
"@

# ---- cent 消歧：分/元并存，应选「分」列（单元格带单位标注）----
$centAnswer = @"
| 用户 ID | 支付金额（分） | 支付金额（元） |
| --- | --- | --- |
| 10 | 29800 分 | 298.00 元 |
"@

# ---- 无单位标注：两列均无单位，应诊断歧义而非猜测 ----
$noUnitAnswer = @"
| 用户 ID | 支付金额总计 | 支付金额明细 |
| --- | --- | --- |
| 10 | 298.00 | 298.00 |
"@

# ---- 单位冲突：一个标注「分」（与 yuan 冲突），另一个无标注，应诊断而非猜测 ----
$conflictAnswer = @"
| 用户 ID | 支付金额（分） | 支付金额总金额 |
| --- | --- | --- |
| 10 | 29800 | 298.00 |
"@

# ---- 单列无歧义 guard：只有一列「支付金额」精确命中 ----
$singleAnswer = @"
| 用户 ID | 支付金额 |
| --- | --- |
| 10 | 298.00 |
"@

# ---- 非 currency 列歧义不受影响：string 列仍报「表头列歧义」----
$stringAmbiguousAssertion = [PSCustomObject]@{
    assertionId = 'synthetic-string-ambiguous-v4'
    type = 'tabularRows'
    description = '字符串列歧义不受货币消歧影响。'
    keyColumns = @('店铺')
    columns = @(
        [PSCustomObject]@{ name = '店铺'; valueType = 'string' }
        [PSCustomObject]@{ name = '排名'; valueType = 'integer' }
    )
    expectedRows = @([PSCustomObject]@{ '店铺' = '海底捞'; '排名' = 1 })
    mode = 'exact'
    expectedRowCount = 1
}

$stringAmbiguousAnswer = @"
| 店铺ID | 店铺名称 | 排名 |
| --- | --- | --- |
| 5 | 海底捞 | 1 |
"@

$tests = @(
    Assert-Synthetic -Name 'currency-yuan-disambiguate-passes' -Assertion (New-CurrencyAssertion -Id 'c1' -CurrencyUnit 'yuan' -ExpectedAmount 298.00) -Answer $yuanAnswer -ExpectedStatus 'PASSED'
    Assert-Synthetic -Name 'currency-cent-disambiguate-passes' -Assertion (New-CurrencyAssertion -Id 'c2' -CurrencyUnit 'cent' -ExpectedAmount 29800) -Answer $centAnswer -ExpectedStatus 'PASSED'
    Assert-Synthetic -Name 'currency-no-unit-marker-fail' -Assertion (New-CurrencyAssertion -Id 'c3' -CurrencyUnit 'yuan' -ExpectedAmount 298.00) -Answer $noUnitAnswer -ExpectedStatus 'FAILED' -ReasonContains '货币列歧义'
    Assert-Synthetic -Name 'currency-unit-conflict-fail' -Assertion (New-CurrencyAssertion -Id 'c4' -CurrencyUnit 'yuan' -ExpectedAmount 298.00) -Answer $conflictAnswer -ExpectedStatus 'FAILED' -ReasonContains '货币列歧义'
    Assert-Synthetic -Name 'currency-single-column-passes' -Assertion (New-CurrencyAssertion -Id 'c5' -CurrencyUnit 'yuan' -ExpectedAmount 298.00) -Answer $singleAnswer -ExpectedStatus 'PASSED'
    Assert-Synthetic -Name 'string-column-ambiguity-unaffected' -Assertion $stringAmbiguousAssertion -Answer $stringAmbiguousAnswer -ExpectedStatus 'FAILED' -ReasonContains '表头列歧义'
)

$tests | Format-Table -AutoSize
$failedTests = @($tests | Where-Object { -not $_.passed })
if ($failedTests.Count -gt 0) {
    $failedTests | ConvertTo-Json -Depth 8 | Write-Host
    throw "新增断言引擎 V4 金额列消歧测试失败：$($failedTests.Count) 项。"
}

Write-Host "全部 $($tests.Count) 项 V4 金额列消歧测试通过。" -ForegroundColor Green
