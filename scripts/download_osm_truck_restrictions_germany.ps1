param(
    [string]$OutputDirectory = "artifacts/osm-de-tiles",
    [int]$TimeoutSeconds = 160
)

$ErrorActionPreference = 'Stop'
$endpoint = 'https://ovp.dresel.systems/api/interpreter'
$userAgent = 'DriveGuard-OSM-Importer/1.0'
$latEdges = @(47.0, 49.0, 51.0, 53.0, 55.0, 56.0)
$lonEdges = @(5.5, 8.0, 10.5, 13.0, 15.5)
$tagPattern = '^(maxheight(:.*)?|maxweight(:.*)?|maxweightrating(:.*)?)$'
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null

$total = 0
$failed = [System.Collections.Generic.List[string]]::new()
for ($row = 0; $row -lt $latEdges.Count - 1; $row++) {
    for ($column = 0; $column -lt $lonEdges.Count - 1; $column++) {
        $south = $latEdges[$row]
        $north = $latEdges[$row + 1]
        $west = $lonEdges[$column]
        $east = $lonEdges[$column + 1]
        $name = 'de-r{0:D2}-c{1:D2}.json' -f $row, $column
        $path = Join-Path $OutputDirectory $name
        if (Test-Path $path) {
            Write-Host "Already downloaded: $name"
            continue
        }

        $bbox = "($south,$west,$north,$east)"
        $query = '[out:json][timeout:' + $TimeoutSeconds + '];area["ISO3166-1"="DE"]["admin_level"="2"]->.de;way["highway"][~"' + $tagPattern + '"~"."](area.de)' + $bbox + ';out center tags;'
        Write-Host "Downloading Germany tile $name ($south,$west,$north,$east)"
        $saved = $false
        for ($attempt = 1; $attempt -le 2 -and -not $saved; $attempt++) {
            try {
                $response = Invoke-WebRequest -Uri $endpoint -Method Post -Body @{ data = $query } -Headers @{
                    'User-Agent' = $userAgent
                    'Accept' = 'application/json'
                } -TimeoutSec ($TimeoutSeconds + 30)
                $json = $response.Content | ConvertFrom-Json
                if ($json.remark) { throw "Incomplete Overpass response: $($json.remark)" }
                $response.Content | Set-Content -LiteralPath $path -Encoding utf8
                $count = @($json.elements).Count
                $total += $count
                Write-Host "  saved $count ways"
                $saved = $true
            } catch {
                Write-Warning "$name attempt $attempt failed: $($_.Exception.Message)"
                if ($attempt -lt 2) { Start-Sleep -Seconds 30 }
            }
        }
        if (-not $saved) { $failed.Add($name) }
        Start-Sleep -Seconds 2
    }
}

Write-Host "Downloaded ways across tiles (duplicates possible): $total"
if ($failed.Count -gt 0) {
    Write-Warning "Failed tiles: $($failed -join ', ')"
    exit 2
}
Write-Host 'All Germany bounding tiles completed.'
