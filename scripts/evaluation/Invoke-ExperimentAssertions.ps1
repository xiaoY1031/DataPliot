param([string]$CasesPath = (Join-Path $PSScriptRoot '../../evaluation/cases.json'))
$ErrorActionPreference = 'Stop'
[Console]::InputEncoding = [System.Text.Encoding]::UTF8
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
. (Join-Path $PSScriptRoot 'DataPilotEvaluation.Assertions.ps1')
$inputData = [Console]::In.ReadToEnd() | ConvertFrom-Json
$cases = (Get-Content -Raw -Encoding UTF8 -LiteralPath $CasesPath | ConvertFrom-Json).cases
$results = foreach ($trial in $inputData.trials) {
    $case = @($cases | Where-Object { $_.caseId -eq $trial.caseId })
    if ($case.Count -ne 1) { throw 'Unknown case' }
    $assertions = @(Invoke-DataPilotAssertions -Answer $trial.answer -Assertions @($case[0].assertions))
    $v1Status = Get-DataPilotCaseStatus -HttpSuccess $true -AssertionResults $assertions
    $status = if ($null -eq $case[0].PSObject.Properties['gold'] -or $null -eq $case[0].gold -or @($case[0].gold.PSObject.Properties).Count -eq 0) { 'UNKNOWN' } else { $v1Status }
    [PSCustomObject]@{ trialId=$trial.trialId; status=$status; v1Status=$v1Status; assertions=$assertions }
}
ConvertTo-Json -InputObject @($results) -Depth 50 -Compress
