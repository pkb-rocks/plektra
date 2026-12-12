# Datenschutzerklärung für Plektra und Plektra Nightly

Gültig für Version 26.12. [English](privacy.md)

Mit Plektra kannst du ohne Konto und ohne Serververbindung auf Android tippen. Patrick Zauner betreut Plektra und Plektra Nightly. Bei Datenschutzfragen oder für die Ausübung deiner Rechte erreichst du ihn unter [pzauner@pastiera.eu](mailto:pzauner@pastiera.eu). Die Kontaktdaten stehen auch im Impressum der App.

## Eingabe auf deinem Gerät

Plektra verarbeitet deine Eingaben und kann den Text in der Nähe des Cursors, die Auswahl und Informationen über das aktive Eingabefeld lesen. Das ermöglicht Texteingabe, Bearbeitung, Wortvorschläge und Korrekturen. Deine Eingaben gelangen in die App, in der du gerade schreibst. Für die weitere Verarbeitung dort gelten die Regeln dieser App.

Die Wörterbücher und optionalen Sprachmodelle arbeiten auf deinem Gerät. Plektra überträgt deine Eingaben für Wortvorschläge an keinen Server. Wenn du die Lernfunktion einschaltest, kann Plektra Wörter, Häufigkeiten und Wortfolgen lokal speichern. Dazu kommen je nach Nutzung Kurzbefehle, Textbausteine, Notizen, Layouts, von dir ausgewählte Bilder und Einstellungen für einzelne Apps. Informationen über installierte Apps dienen der Auswahl von Startzielen und der Anwendung deiner Einstellungen.

Der Verlauf der Zwischenablage speichert kopierte Texte lokal. Normale Einträge verfallen nach der von dir eingestellten Dauer. Angeheftete Einträge und Einträge ohne Zeitlimit bleiben bis zum Löschen gespeichert. Für als vertraulich gekennzeichnete Texte gilt eine eigene Frist von einer bis 120 Minuten. Die kopierende App kennzeichnet vertrauliche Inhalte unter Umständen nicht. Kopiere daher keine Texte, die nicht im Verlauf erscheinen sollen.

## Hardwaretastaturen und freiwilliger Bedienungshilfedienst

Für Hardwarefunktionen liest Plektra Informationen über angeschlossene Eingabegeräte und Tastenereignisse. Mit deiner Bluetooth-Freigabe kann Plektra den Zustand einer kompatiblen Tastatur abfragen, Geräteeinstellungen speichern und deine Änderungen übertragen.

Die Vollversionen bieten einen freiwilligen Android-Bedienungshilfedienst für Kurzbefehle des Clicks Power Keyboard. Mit deiner Zustimmung und der Android-Freigabe kann Android dem Dienst das Drücken und Loslassen von Tasten aller Tastaturen über App-Grenzen hinweg melden, auch in Passwortfeldern. Tastencodes, Modifikatoren, Zeitpunkte und Geräteinformationen können erkennen lassen, was du tippst. Der Dienst prüft Gerät und Belegung lokal. Er führt zugewiesene Aktionen aus oder reicht umbelegte Tasten und Kombinationen an die aktive Plektra-Tastatur weiter. Andere Tasten bleiben unverändert. Der Dienst liest keine Bildschirminhalte, führt keinen Tastenverlauf und sendet keine Tastendrücke an einen Server. Weitergeleitete Ereignisse durchlaufen die übliche Tastaturverarbeitung einschließlich der lokalen Lernfunktion und der Aufzeichnung bei ausdrücklich gestarteten Tippübungen.

Die Zustimmung gilt für diese Installation. Du kannst sie unter **Sondertasten** widerrufen oder den Dienst in den Android-Bedienungshilfen ausschalten. Du kannst weiterhin tippen.

## Netzwerkfunktionen

- **Downloads und Aktualisierungen.** Für Versionshinweise, verfügbare Sprachen und Layouts ruft Plektra Dateien von pkb.rocks und GitHub ab. Du entscheidest über das Laden von Sprachmodellen. Direkt vertriebene Versionen können zusätzlich auf GitHub nach App-Updates suchen. Die Anbieter sehen die IP-Adresse, die angefragte Ressource und übliche Verbindungsdaten. Siehe die [Datenschutzerklärung von GitHub](https://docs.github.com/de/site-policy/privacy-policies/github-general-privacy-statement).
- **Spracheingabe.** Bei Cloud-Diktat überträgt Plektra nach Mikrofonfreigabe die Aufnahme verschlüsselt zur Transkription an OpenAI oder OpenRouter. Beim Live-Diktat geschieht dies schon während des Sprechens. Die Anfrage kann Sprache, Modell und deinen Zugangsschlüssel enthalten. OpenRouter kann die Aufnahme an den Modellanbieter weiterreichen. Auch das Prüfen des Schlüssels und der Abruf der Modellliste kontaktieren den Anbieter. Plektra verschlüsselt gespeicherte API-Schlüssel mit Android Keystore und schließt sie von der Android-Sicherung aus. Du kannst sie in den Spracheinstellungen entfernen. Die Speicherung beim Anbieter hängt von Dienst, Modell und Konto ab. Siehe [OpenAI](https://platform.openai.com/docs/guides/your-data) und [OpenRouter](https://openrouter.ai/docs/guides/privacy/data-collection). Wechselst du zum Diktieren zu einer anderen Tastatur, erhält diese Zugriff auf das Eingabefeld. Es gelten ihre Datenschutzregeln.
- **Tipptraining.** Bei einer gestarteten Übung speichert Plektra Übungstext, Korrekturen, Eingabeereignisse, Zeitpunkte und Tastaturkonfiguration lokal. Du kannst die Sitzungen im Tipptraining löschen oder exportieren. Die Google-Play-Pakete dieser Version enthalten kein Uploadziel. Falls deine Version eine Freigabe anbietet, kann Plektra mit deiner gesonderten Zustimmung gespeicherte Sitzungen einschließlich älterer Übungen an plektra.pkb.rocks übertragen, um die Eingabe zu verbessern. Vor dem Versand verschlüsselt die App die Daten für den Projektbetreuer. Der Server erhält die verschlüsselten Daten, Sitzungsprüfsummen, App-Version und Verbindungsinformationen. Der Projektbetreuer kann die Sitzungen entschlüsseln. Auch ohne Freigabe kannst du lokal üben.

## Speicherung und Löschung

Du kannst gespeicherte Inhalte in der jeweiligen Funktion entfernen oder in Android den App-Speicher löschen, um alle lokalen Daten zu entfernen. Das Ausschalten einer Funktion löscht bisher gespeicherte Inhalte nicht automatisch. Abhängig von den Geräteeinstellungen kann Android Einstellungen, eigene Layouts, Wörterbucheinträge und Designbilder sichern. Bei Export und Teilen wählst du die empfangende App, den Ordner oder den Dienst selbst. Sicherungen und exportierte Kopien verwaltest du dort getrennt.

Löschst du eine Sitzung auf dem Gerät, bleibt eine bereits übertragene Kopie davon unberührt. Für deren Löschung wende dich möglichst mit der Sitzungskennung an den Projektbetreuer. Der Empfangsdienst nennt keine automatische Löschfrist. Daten bei einem Sprachanbieter oder einer anderen App lässt du dort löschen. Sende bei Supportanfragen keine Passwörter, API-Schlüssel oder persönlichen Eingabeproben mit.

Für Auskunft, Berichtigung, Löschung, Einschränkung, Datenübertragbarkeit, Widerspruch und Widerruf deiner Einwilligung kannst du dich an den Projektbetreuer wenden. Der Widerruf gilt für die Zukunft. Du kannst dich auch bei einer Datenschutzaufsichtsbehörde beschweren.
