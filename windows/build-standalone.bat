@echo off
REM Versi mandiri (tanpa perlu install runtime) - ukuran lebih besar (~60 MB)
dotnet publish PCRemote.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -o dist-standalone
echo.
echo Selesai. Jalankan dist-standalone\PCRemote.exe
pause
