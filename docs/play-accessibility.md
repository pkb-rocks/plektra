# Google Play – Clicks-Tastenfilter

Beide Play-Apps enthalten den Dienst. Deklaration, Video und Datensicherheit pro Paket pflegen. Die Prüfung durch Google steht aus.

| App | Paket | Release |
| --- | --- | --- |
| Plektra | `rocks.pkb.plektra.unsovereign` | `playStableRelease` |
| Plektra Nightly | `rocks.pkb.plektra.unsovereign.nightly` | `playNightlyRelease` |

## Deklaration

Nach [Googles AccessibilityService-Richtlinie](https://support.google.com/googleplay/android-developer/answer/10964491?hl=en) in beiden Apps die Erklärung zur AccessibilityService API unter App-Inhalte ausfüllen. Primärzweck ist eine allgemeine Tastatur. »Accessibility tool« verneinen, `isAccessibilityTool` nicht setzen. Zweck »App functionality«. Für das Begründungsfeld eignet sich folgender Text.

> Android can handle the Launcher (left Meta) key before an input method receives it. Users can opt into a hardware key filter to remap this button and other special buttons on a Clicks Power Keyboard. Android may deliver key events from any hardware keyboard across apps. We check the device and mapping locally. A matching button triggers a fixed assigned action or sends remapped keys and chords to the active Plektra input method. Unrelated keys pass through. The service does not inspect windows, keep a keystroke history or upload events. During optional typing exercises, the keyboard locally records forwarded key events. In builds with training uploads, users can separately consent to sending recorded sessions to the maintainer. Users can decline, withdraw consent in Special buttons or disable the service in Android settings.

Die Frage nach Erhebung oder Weitergabe über die API anhand der [Datensicherheitsmatrix](play-data-safety.md) beantworten. Für den lokalen Filter ist »No« begründbar, wenn der konkrete Build keine Ereignisse oder daraus gewonnenen Daten an externe Empfänger überträgt und die Übergabe an die gewählte Ziel-App der erwarteten Eingabe entspricht. Bei aktiviertem Trainingsupload enthält eine mit Einwilligung übermittelte Übung ggf. weitergeleitete Tastenereignisse. In diesem Fall »Yes« für die Erhebung wählen und App-Interaktionen, sonstige nutzergenerierte Inhalte und den Auswertungszweck der Trainingsspende angeben. Die gesonderte Zustimmung zur Spende ist keine Ausnahme von der Erhebung. Bei einer Frage nach *Zugriff* die Tastendaten ausdrücklich angeben. Android stellt sie vor dem Gerätefilter bereit.

## Kurzes Video pro Paket

1. Mit sauberem Einwilligungszustand, ausgeschaltetem Dienst und verbundenem Clicks Power Keyboard beginnen. App über das Symbol öffnen, App-Identität zeigen. Plektra als Eingabemethode einrichten. Nur Testtext verwenden. Bei identischen Dienstnamen die andere Variante für die Aufnahme auf einem separaten Testprofil halten.
2. »Keyboards & Devices« → »Clicks Power Keyboard« → »Special buttons« → [»Android Clicks-button interception«](https://pkb.rocks/settings/clicks.buttons.key_filter) zeigen. Falls die Suche benutzt wird, auch den Weg über »Launcher button« und die Zeile darüber zeigen. Bluetooth-Abfragen gesondert behandeln.
3. Erklärung vollständig lesbar zeigen, langsam bis zum Ende scrollen. »Decline« antippen, Verbleib in der App und normales Tippen ohne Filter zeigen. Dieselbe Zeile erneut öffnen.
4. »Agree and open settings« antippen, den Plektra-Dienst in Android auswählen, Systemwarnung und ausdrückliche Freigabe aufnehmen. Zurück zu Plektra und Status zeigen. Die Android-Beschreibung ersetzt die Erklärung in der App nicht.
5. »Launcher button« auf »Open Plektra« legen. Aus einer anderen App die physische Taste drücken und das Öffnen der Einstellungen zeigen. Tastendruck per Kamera oder Untertitel kenntlich machen. An einer anderen Tastatur unveränderte Eingabe zeigen.
6. Wenn die Aufnahme das Tipptraining zeigt, die separate Aktivierung, die lokale Aufzeichnung weitergeleiteter Tasten während der Übung und gegebenenfalls den gesonderten Freigabedialog zeigen. Keine Trainingsdaten für das Video absenden.
7. Unter »Special buttons« erneut öffnen, »Withdraw consent« wählen. Dieselbe Taste löst die Aktion nicht mehr aus. Android-Schalter und lokale Einwilligung sind getrennt. Dienst anschließend in Android ausschalten.
8. Video ohne Login für die Prüfer erreichbar machen und Link für das richtige Paket testen. Die Aufnahme muss Öffnen, vollständige Erklärung, Ablehnung, erneuten Aufruf, Zustimmung und Android-Freigabe enthalten. Keine vertraulichen Benachrichtigungen oder Eingaben zeigen.

## Technische Abnahme vor Einreichung

- In beiden zusammengeführten Play-Manifesten Dienst, Bindeberechtigung und XML prüfen. Nur die Fähigkeit zum Tastenfiltern ist statisch nötig. Keine Fensterereignisse, kein Fensterinhalt, keine Gesten. [Android erlaubt die dynamische Filteranforderung](https://developer.android.com/reference/android/accessibilityservice/AccessibilityServiceInfo#flags). Die derzeitige Zuordnung hängt allein von Tastenereignissen ab.
- Systemschalter direkt oder über den allgemeinen Android-Kurzbefehl einschalten, ebenso Update mit bereits eingeschaltetem Dienst testen. Ohne lokale Einwilligung darf kein Filter angefordert werden. Nach Zustimmung beim bereits gebundenen Dienst und nach Prozessneustart prüfen. Widerruf muss sofort wirken, auch bei gehaltener Taste. Die lokale Einwilligung bleibt beim Abschalten in Android erhalten. Eine Neuinstallation übernimmt sie nicht aus Android Auto Backup.
- Zurück und Tippen außerhalb schließen ohne neue Zustimmung. Mit TalkBack, großer Schrift und Querformat prüfen, ob vollständige Erklärung und beide Schaltflächen erreichbar sind. Bei konkurrierenden Tastenfiltern die tatsächliche Zuteilung prüfen. Der angezeigte Status beschreibt Schalter und Einwilligung. TalkBack bleibt eingeschaltet.
- Ohne aktiven Editor müssen zur Weiterleitung bestimmte Tasten unverändert durchgehen. Direkte Aktionen wie »Open Plektra« brauchen keinen Editor. Native Belegungen, andere Tastaturen, gehaltene Modifikatoren und Loslassen prüfen. Bestehende Tests `AccessibilitySettingsLauncherTest` und `ClicksLauncherAccessibilityKeyMapperTest` einbeziehen.
- Bei `stableNoAccessibility` und `nightlyNoAccessibility` müssen Dienst, Einstiegszeile und Launcher-Belegung fehlen. Allgemeine Android-Bedienungshilfen und normale Eingabe prüfen.
