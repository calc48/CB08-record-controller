param([string]$Docx, [string]$Pdf = "")
$ErrorActionPreference = "Stop"
$word = New-Object -ComObject Word.Application
$word.Visible = $false
$word.DisplayAlerts = 0
$doc = $null
try {
    $doc = $word.Documents.Open($Docx, $false, $true)
    $doc.Repaginate()
    $total = $doc.ComputeStatistics(2)
    Write-Output "PAGES $total"
    Write-Output "TABLES $($doc.Tables.Count)"
    for ($i = 1; $i -le $doc.Tables.Count; $i++) {
        $t = $doc.Tables.Item($i)
        $s = $t.Range.Start
        $e = [Math]::Max($s, $t.Range.End - 1)
        $sp = $doc.Range($s, $s).Information(3)
        $ep = $doc.Range($e, $e).Information(3)
        $txt = $t.Range.Text.Substring(0, [Math]::Min(50, $t.Range.Text.Length)).Replace("`r", " ").Replace("`a", " ").Replace("`n", " ")
        Write-Output ("TABLE {0} pages={1}-{2} rows={3} cols={4} :: {5}" -f $i, $sp, $ep, $t.Rows.Count, $t.Columns.Count, $txt)
    }
    Write-Output "--- DONE ---"
    if ($Pdf -ne "") {
        $doc.ExportAsFixedFormat($Pdf, 17)
        Write-Output "PDF $Pdf"
    }
} finally {
    if ($doc -ne $null) { $doc.Close($false) }
    $word.Quit()
    [System.Runtime.InteropServices.Marshal]::ReleaseComObject($word) | Out-Null
}
