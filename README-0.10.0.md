# DashBackup 0.10.0 – Smart Storage & OTA

## Aktualizacja lokalna
- Zachowaj istniejący projekt, `local.properties` i oryginalny `%USERPROFILE%\.android\debug.keystore`. Nie odinstalowuj aplikacji.
- Rozpakuj ZIP do projektu. `./gradlew.bat testDebugUnitTest assembleDebug` (PowerShell: `.\gradlew.bat ...`).
- Sprawdź podpis poprzedniego APK i nowego przez `apksigner verify --print-certs`. W przesłanym 0.9.2 znaleziono certyfikat Android Debug SHA-256 `dd4f776dbe8925f5711dfd66f3b29293db0e886b290a9b235141d546b179a63d`. Jest to odczyt z archiwum, nie weryfikacja APK aktualnie na telefonie.
- `adb install -r app\build\outputs\apk\debug\app-debug.apk`. Jeżeli błąd podpisu, zatrzymaj się, nie odinstalowuj i nie kasuj danych.
- W ustawieniach wybierz rezerwę (domyślnie 10 GB) i kolejność. Plan kopiuje całe pliki w kolejności do momentu, gdy kolejny nie mieści się w rezerwie. Zmiany wolnej przestrzeni są sprawdzane przed plikiem i przed zapisami bloków. Inne błędy I/O nadal mogą zatrzymać sesję. Nie ma gwarancji rezerwy przy równoczesnych zapisach innych aplikacji.
- Częściowy backup zapisuje raport i pozostawia oryginały. Po zwolnieniu miejsca kliknij Rozpocznij backup karty. Obecna deduplikacja sprawdza istniejące kopie w archiwum; po usunięciu z telefonu pliki mogą zostać pobrane ponownie (nie zakładamy, że istnieją gdzieś indziej).

## GitHub (wariant publicznego repozytorium)
- Utwórz puste repozytorium DashBackup. Publiczne = widoczny kod i APK; wybierz tę opcję tylko jeśli ją akceptujesz. Prywatne źródła wymagają osobnego publicznego repozytorium wydań i innego workflow. Nie wpisuj PAT w aplikacji.
- Zainstaluj GitHub CLI i zaloguj się `gh auth login`. Uruchom w katalogu projektu `powershell -ExecutionPolicy Bypass -File .\Setup-GitHub.ps1 -Repository TWOJ_LOGIN/DashBackup`.
- Skrypt dla standardowego klucza debug weryfikuje odcisk przed zapisaniem go do GitHub Actions Secrets. Nie generuj nowego klucza, nie wysyłaj klucza w czacie. Zabezpiecz repo (2FA, zaufane osoby, nie uruchamiaj niezaufanych workflow) i zachowaj lokalną kopię klucza. Sekrety mogą być użyte przez workflow z odpowiednimi uprawnieniami.
- Przed pierwszym commitem sprawdź, że `.gitignore` działa i żaden klucz, token, plik prywatny czy lokalna ścieżka nie jest śledzona. W nowym repo dodaj tylko wymienione pliki projektu i workflow.
- Push kodu v0.10.0 na GitHub. W Actions -> Build signed DashBackup release -> Run workflow z gałęzi głównej. Można też wypchnąć tag v0.10.0. Workflow buduje podpisaną wersję release, testuje, porównuje certyfikat i publikuje APK i update.json. Nie nadpisuje istniejących wydań.
- W DashBackup -> Ustawienia -> Aktualizacje wpisz OWNER/DashBackup i sprawdź aktualizacje. W v0.10.0 powinien pojawić się komunikat o aktualności (po opublikowaniu wydania).
- Dopiero teraz nadpisz projekt źródłami v0.10.1 i wypchnij commit. Uruchom workflow ponownie (lub wypchnij tag v0.10.1). Na telefonie w 0.10.0 kliknij Sprawdź aktualizacje -> Pobierz i zainstaluj. Android wymaga potwierdzenia, może wymagać zezwolenia na instalację z DashBackup. Jeśli otworzą się ustawienia, wróć i kliknij Zainstaluj ponownie. Nie usuwaj dotychczasowej aplikacji.

## Testy
- Testy czystej logiki limitu i parsowania dat znajdują się w app/src/test. Pełnej kompilacji Android/Compose, testu CI i rzeczywistej aktualizacji nie wykonano w środowisku przygotowania plików.
- Włącz symulację i ustaw rezerwę tak, aby sprawdzić pełny backup i częściowy; użyj testowych plików. Przy bardzo dużej wolnej pamięci użyj testowego limitu w testach jednostkowych zamiast celowego zapełniania telefonu. Sprawdź odłączenie czytnika, anulowanie, ponowienie, historię i SHA-256. Następnie rzeczywistą kartę.
