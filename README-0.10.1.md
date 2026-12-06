# DashBackup 0.10.1 – Date Filter

To drugie wydanie do testu aktualizacji OTA. Najpierw zainstaluj lokalnie 0.10.0 i opublikuj je na GitHub. Dopiero potem wgraj te źródła i opublikuj 0.10.1. Na telefonie z 0.10.0 wybierz Ustawienia -> Aktualizacje -> Sprawdź aktualizacje -> Pobierz i zainstaluj.

Po aktualizacji wybierz zakres dat przy podłączeniu karty (domyślnie pytanie jest włączone). W ustawieniach można przywrócić dotychczasowe bezobsługowe kopiowanie wszystkich dat. Daty graniczne są włączone. Dla VIOFO źródłem jest nazwa `YYYY_MMDD_HHMMSS_...`; dla innych nazw fallback to data modyfikacji w lokalnej strefie telefonu. Przy całej karcie i ograniczeniu dat foldery bez plików nie są celowo kopiowane. Jeśli kamera ma błędny zegar, wybierz zakres odpowiadający nazwom plików.

Testy: dzień 27.11 (F i R), zakres 27–30.11, plik spoza zakresu, rezerwa pamięci, ponowienie tego samego zakresu po częściowym backupie, tryb automatyczny bez pytania. Nie usuwaj istniejących danych aplikacji.

Szczegóły konfiguracji GitHub i ograniczenia: README-0.10.0.md.
