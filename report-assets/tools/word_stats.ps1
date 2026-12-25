param([string]$Docx)
$ErrorActionPreference = "Stop"
$word = New-Object -ComObject Word.Application
$word.Visible = $false
$word.DisplayAlerts = 0
$doc = $null
try {
    $doc = $word.Documents.Open($Docx, $false, $true)
    $doc.Repaginate()
    Write-Output ("PAGES=" + $doc.ComputeStatistics(2))
    Write-Output ("WORDS=" + $doc.ComputeStatistics(0))
    Write-Output ("CHARACTERS=" + $doc.ComputeStatistics(3))
    Write-Output ("CHARACTERS_WITH_SPACES=" + $doc.ComputeStatistics(5))
    Write-Output ("PARAGRAPHS=" + $doc.ComputeStatistics(4))
    Write-Output ("TABLES=" + $doc.Tables.Count)
    Write-Output ("INLINE_SHAPES=" + $doc.InlineShapes.Count)
} finally {
    if ($doc -ne $null) { $doc.Close($false) }
    $word.Quit()
    [System.Runtime.InteropServices.Marshal]::ReleaseComObject($word) | Out-Null
}
