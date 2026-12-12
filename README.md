# CMF AI Chat

I made this app so I could ask DeepSeek questions right from my CMF Watch Pro 2. You can type on the English QWERTY keyboard or dictate a question. Replies appear as they come in, and you can scroll through them with the crown.

| Menu | Keyboard | Chat |
| --- | --- | --- |
| ![Watch menu](docs/menu.png) | ![English QWERTY keyboard](docs/keyboard.png) | ![Chat on the watch](docs/chat.png) |

Screenshots from the FMC simulator.

You'll need a CMF Watch Pro 2 with FMC App Loader, an Android 12+ phone, and your own DeepSeek API key. DeepSeek charges for API requests. The app stores the key encrypted on your phone. [Get an API key](https://platform.deepseek.com/api_keys) · [DeepSeek pricing](https://api-docs.deepseek.com/quick_start/pricing/)

## Install

1. Download the ZIP from [Releases](../../releases) and extract the `.wp2app` and `.apk`.
2. With the watch app closed, open FMC in Chrome or Edge and install the `.wp2app` under **Developer → Local build**. Close the FMC tab afterward. [FMC App Loader](https://fmc.tools/)
3. Install the APK on the phone paired with your watch through Nothing X. Open **CMF AI Chat**, grant Bluetooth and microphone access, enter your API key, then tap **Save and start**.
4. On the watch, open **Custom Apps → ai-chat**. Once it says **READY**, you can start typing.

Dictation runs through Android and may use your phone's microphone. You can edit the transcript before sending it.

This is an unofficial community app built with the [FMC Watch SDK](https://github.com/fmctools/cmf-watch-sdk). See [build instructions](BUILDING.md) and [third-party notices](THIRD-PARTY-NOTICES.txt).
