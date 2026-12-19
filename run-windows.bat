@echo off
cd /d "%~dp0"
echo Open http://localhost:8080 once RelayPay starts.
if exist relaypay.jar (
 java -jar relaypay.jar
) else (
 call mvn spring-boot:run
)
pause
