@echo off
REM Butuh .NET 8 SDK  ->  https://dotnet.microsoft.com/download/dotnet/8.0
REM Hasil: dist\PCRemote.exe (1 file, butuh .NET 8 Desktop Runtime di PC)
dotnet publish PCRemote.csproj -c Release -r win-x64 --self-contained false -p:PublishSingleFile=true -o dist
echo.
echo Selesai. Jalankan dist\PCRemote.exe
pause
