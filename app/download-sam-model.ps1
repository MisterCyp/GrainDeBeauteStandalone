$ErrorActionPreference = 'Stop'
$modelDirectory = Join-Path $PSScriptRoot 'src/main/assets'
$base = 'https://huggingface.co/cstr/sam2.1-hiera-tiny-ONNX/resolve/main'
$files = @{
    'encoder.onnx' = '4fda6e68561e27808cedffa8689749a622bba5f11ba66f4ca4e3a8a9f6360db5'
    'decoder.onnx' = '0ae944e08e55814c19afa4d143ef07b1a3dbad2decd77c15ec3ab220b9f57247'
}
New-Item -ItemType Directory -Force $modelDirectory | Out-Null
foreach ($name in $files.Keys) {
    $target = Join-Path $modelDirectory "sam-$name"
    if ((Test-Path -LiteralPath $target) -and (Get-FileHash -LiteralPath $target).Hash -eq $files[$name]) { continue }
    $temporary = "$target.download"
    curl.exe --fail --location --silent --show-error --retry 2 --output $temporary "$base/$name"
    if ($LASTEXITCODE -ne 0) { throw "Échec du téléchargement de $name" }
    if ((Get-FileHash -LiteralPath $temporary).Hash -ne $files[$name]) { throw "Empreinte invalide pour $name" }
    Move-Item -LiteralPath $temporary -Destination $target -Force
}
$license = Join-Path $modelDirectory 'SAM2-LICENSE.txt'
if (-not (Test-Path -LiteralPath $license)) {
    curl.exe --fail --location --silent --show-error --retry 2 --output "$license.download" 'https://raw.githubusercontent.com/facebookresearch/sam2/2b90b9f5ceec907a1c18123530e92e794ad901a4/LICENSE'
    if ($LASTEXITCODE -ne 0) { throw 'Échec du téléchargement de la licence SAM 2' }
    Move-Item -LiteralPath "$license.download" -Destination $license
}
