# Privacy / Datenschutz

*Deutsch weiter unten.*

## English

WishBoard does not have the Android internet permission and cannot send anything anywhere by itself. The ONNX Runtime library used for swipe recognition contains Microsoft telemetry; WishBoard switches it off and removes the network permissions the library asks for.

**What stays on your phone**

- Your settings, your personal dictionary (including words you picked in the suggestion bar) and, if enabled,
  the clipboard history and emoji history, as in FlorisBoard.
- A small technical log of decoding times (`swipe-neural/timing.log` in the app's folder). It contains timings
  only, never text.

**Usage log (optional, off by default)**

If you switch it on under Settings → Help improve swipe typing → Usage log, WishBoard writes to a file in the
app's folder on your phone:

- every swipe the decoder handled: the finger path, the key positions, the words it considered and the word it
  typed;
- which word you then picked in the suggestion bar;
- snapshots of the text in the field you are typing in (about 250 characters before and 130 after the cursor),
  so that the words you finally kept can be compared with what the decoder typed;
- the name of the app you type in, and the phone model.

Nothing is recorded in password, number and phone fields, in incognito mode, or in apps that ask keyboards not
to learn from them. The file leaves the phone only if you share it yourself with the "Share log" button. You
can delete it at any time with "Delete log". Anything you type in other fields, including private messages,
can end up in this file, so read it or delete it before sharing if in doubt.

**Swipe Collector**

The Swipe Collector (Settings → Help improve swipe typing) records swipes of prompted example sentences into
a file on your phone. It records nothing else and is also shared only by you.

## Deutsch

WishBoard hat keine Internetberechtigung und kann von sich aus nichts versenden. Die Bibliothek ONNX Runtime, die die Wischerkennung ausführt, enthält Telemetrie von Microsoft; WishBoard schaltet sie ab und entfernt die Netzwerkberechtigungen, die die Bibliothek anfordert.

**Was auf dem Handy bleibt**

- Deine Einstellungen, dein Wörterbuch (auch die Wörter, die du in der Vorschlagsleiste gewählt hast) und, falls
  eingeschaltet, der Verlauf von Zwischenablage und Emojis, wie bei FlorisBoard.
- Ein kleines technisches Protokoll der Rechenzeiten (`swipe-neural/timing.log` im Ordner der App). Es enthält
  nur Zeiten, nie Text.

**Nutzungsprotokoll (optional, standardmäßig aus)**

Wenn du es unter Einstellungen → Wischtippen verbessern helfen → Nutzungsprotokoll einschaltest, schreibt
WishBoard in eine Datei im Ordner der App auf deinem Handy:

- jedes gewischte Wort: den Fingerweg, die Tastenpositionen, die erwogenen Wörter und das geschriebene Wort;
- welches Wort du danach in der Vorschlagsleiste gewählt hast;
- Momentaufnahmen des Textes im Eingabefeld (etwa 250 Zeichen vor und 130 nach dem Cursor), damit die Wörter,
  die du am Ende stehen gelassen hast, mit dem verglichen werden können, was die Erkennung geschrieben hat;
- den Namen der App, in der du tippst, und das Handymodell.

Nichts wird in Passwort-, Zahlen- und Telefonfeldern, im Inkognito-Modus oder in Apps aufgezeichnet, die
Tastaturen bitten, nicht von ihnen zu lernen. Die Datei verlässt das Handy nur, wenn du sie selbst mit
„Protokoll teilen“ weitergibst. Mit „Protokoll löschen“ kannst du sie jederzeit löschen. Alles, was du in
anderen Feldern tippst, auch private Nachrichten, kann in dieser Datei landen: Lies sie im Zweifel vor dem
Teilen durch oder lösche sie.

**Wischwörter sammeln**

„Wischwörter sammeln“ (Einstellungen → Wischtippen verbessern helfen) zeichnet gewischte Beispielsätze in einer
Datei auf deinem Handy auf. Es zeichnet nichts anderes auf, und auch diese Datei teilst nur du selbst.
