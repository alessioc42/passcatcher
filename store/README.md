# Browser stores

`scripts/publish.sh` submits the extension to both stores after the app is public. It skips a store that isn't set up, or that already has the current extension. To do only this part:

```bash
python3 scripts/publish_extension.py check          # Test the logins
python3 scripts/publish_extension.py status         # Versions and reviews
python3 scripts/publish_extension.py submit X.Y.Z   # Submit dist/extension/, for example after a failure
```

Chrome reviews usually take a few days, sometimes weeks. The app and the extension don't go live together, so a new app must keep working with the extension before it.

## Logins

They are in `~/.local/share/passcatcher-signing/stores.json`, or the file in `PASSCATCHER_STORES`. Leave out a store to skip it. Run `chmod 600` on this file and on the key file.

```json
{
  "chrome": {
    "publisherId": "...",
    "itemId": "32 letters",
    "serviceAccountFile": "~/.local/share/passcatcher-signing/chrome-service-account.json"
  },
  "firefox": { "issuer": "user:...", "secret": "..." }
}
```

## Firefox, once

1. Sign in at [addons.mozilla.org](https://addons.mozilla.org/developers/) and accept the developer agreement.
2. Create an [API key](https://addons.mozilla.org/developers/addon/api/key/) and put it into `stores.json`.

The first submission creates the listing from the files in this directory. If it breaks off, run `submit` again: it adds what is missing. Later ones only add a version, so change texts and pictures on the website.

## Chrome, once

The API can't create the first version.

1. Turn on two-step verification for the Google account.
2. In the [developer dashboard](https://chrome.google.com/webstore/devconsole/), choose **New item** and upload `PassCatcher-Companion-X.Y.Z-chromium-unsigned.zip` from the GitHub release.
3. Fill in **Store listing** with [the description](description.en.txt), [the German one](description.de.txt) and [the screenshots](screenshots). Category: Tools. Icon: [icon-128.png](../extension/icons/icon-128.png).
4. Fill in **Privacy** with the texts below, and submit.
5. In Google Cloud, enable the Chrome Web Store API and [create a service account](https://developer.chrome.com/docs/webstore/service-accounts) with a JSON key. Add its email address in the dashboard under **Account**.
6. Put the publisher ID, the item ID and the path of the key into `stores.json`.

### Texts for the Privacy tab

**Single purpose:** Opens wallet passes and sends them to the PassCatcher app on the user's phone.

| Permission | Reason |
|---|---|
| `downloads` | Notices when a wallet pass is downloaded, to open it in the extension. |
| `contextMenus` | Adds the entry that sends a wallet link or opens a pass. |
| `storage` | Keeps the open pass in memory, so it survives a reload of its tab. |
| `scripting` | Reads a pass that exists only inside the page where the user clicked it (a `blob:` address). Runs only there. |
| Host permissions | `file:///*` reads the pass that was just downloaded, if the user allows access to files. Website access is optional. It is requested to read the pass the user clicked. |

**Remote code:** No.

**Data:** Select *Personally identifiable information* and *Website content*. A pass can contain a name, and it is sent to the user's own phone. Confirm all three statements about the use of data.

**Privacy policy:** <https://passcatcher.alessioc42.dev/privacy/>

**Notes for the reviewer:** [reviewer-notes.txt](reviewer-notes.txt)
