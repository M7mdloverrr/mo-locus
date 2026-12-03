# The model picker: your models

Status: unreleased. Code: `PickerModels.kt` (core/model), `AppSettings.pickerModels`, `SettingsRepository.changePickerModels`
and `seedPickerModels`, `ModelDirectory.seedPicker` and `reload` (core/data), `ModelBrowser.kt` (core/ui),
`ModelPick.kt` `buildModelPicker` and `ModelSheet.kt` (feature/chat), `ModelsSettings.kt` (feature/settings). No
database change; one new read-only query (`ConversationDao.modelOverrides`).

## The problem

The model sheet listed every model of every provider: favourites and recents on top, then each provider's whole
list (the chat's provider open). An aggregator or a local server lists hundreds: OpenRouter's `/models` returns
500+ ids, so the chat's provider alone was a wall of rows (capped at 40 with "N more; search to narrow"), and the
models a person actually uses were somewhere in it.

## What the sheet lists now

Each provider has **your models**: the models its group lists. The sheet shows favourites, recent picks, then per
provider its default, the chat's own model (marked In use, even when it isn't one of your models) and your models,
in the provider's list order. Nothing else is listed until searched.

- **Search still finds every model of every provider.** Matches among the listed models stay under their provider;
  matches from outside your models come after, all providers together, under **Other models** ("Not in your
  models. Pick one for this chat, or add it so it's always listed."). A row there can be picked for this chat
  directly (it becomes a recent pick, as any pick), and its trailing **+** adds it to your models (TalkBack: "Add
  GPT-5 to your models"). At most 40 show, with "N more; search to narrow."
- **The provider line** reads "Default: gpt-5 · 12 of 534 models" while choosing, "· 534 models" while listing all.
- **Add models** (choosing) or **Choose which models are listed** (listing all, hosted providers only) at the foot
  of an open provider card opens the browser below over the sheet.
- **Nothing chosen beyond the default:** the card says "Only the default is listed. Add the models you use, or
  search to find any model."
- **Loading / failed / offline:** your models are listed from the stored ids even before the list loads or when
  it can't (offline): "Loading models…", or "Couldn't load the model list: …. Your models are still listed." with
  **Try again** (`ModelDirectory.reload`, which fetches whatever the list's age). A chosen model the loaded list no
  longer has is still listed, marked "Not in the provider's list".
- **Footer:** "Choose the models each provider lists" opens Settings → Models; it shares one card with "Get an
  on-device model".

Compare's second model and the plan's "Run with" model are listed under their provider in those modes even when
they aren't your models (`keep`), and the Compare / Run with rules (the chat's own model, models that can't serve
the chat) apply to Other models rows the same way.

## The browser: "Models in the picker"

`ModelBrowserSheet` (core/ui), opened from the model sheet's card and from Settings → Models → a provider →
**Models in the picker** (its line: "Every model the provider lists", "12 of 534 models", or "12 models chosen"
before the list has loaded), placed under the model and context window fields. Changes apply at once; Done closes it.

- **List every model** switch on top. Off: only the ticked models, plus the default.
- A count: "12 of 534 models in the picker" (plural on the total).
- Search over name and id (every word must match).
- Quick filters, each shown only when some model qualifies from what's already known (the provider's list, the
  models.dev catalogue when it's on, the built-in rules): **Your models** (while choosing), **Tools**, **Vision**,
  **Long context** (128K or more), **Free** (OpenRouter's `:free` variants, or a catalogue price of zero).
- One row per model: logo, name, id or detail, chips (window, Tools, Vision, Free), and a checkbox. The whole row
  toggles it (TalkBack: a checkbox, "In the picker" / "Not in the picker"). The default is ticked and can't be
  cleared ("Default, always listed"). Unticking a model while every model is listed switches to choosing all the
  others.
- States: loading ("Loading the provider's models…"), failed (a caution banner: "Couldn't load the model list: …",
  "The models you chose stay in the picker. Try again when you're online.", **Try again**; the chosen ids stay
  listed, without being called missing, so they can still be removed), an empty list ("This provider lists no
  models. Chats can still use its default."), and no match ("No model matches.").

The list is a `LazyColumn` in a non-scrolling `LocusSheet`, so 500+ rows don't compose at once.

## Defaults and migration

`AppSettings.pickerModels: Map<providerId, PickerChoice(all, chosen)>`, in the settings DataStore. Settings saved
before it read as an empty map (the field has a default; the JSON store ignores unknown keys both ways), and
reading writes nothing. It isn't sealed: it only decides what a sheet shows.

A provider with **no entry** (`PickerModels.view`):

- list not loaded yet, or **20 models or fewer** (`SMALL_LIST`): lists every model, exactly as before. Nothing is
  stored, so a local server that later grows past 20 is seeded then.
- **more than 20:** lists the **seed**, and the first time such a list loads `ModelDirectory` stores it
  (`seedPicker`), so it stays put as recents come and go. The seed (`PickerModels.referenced`) is every model
  something uses for that provider: its default, favourites, recent picks, backup models, the helper model,
  Compare's turns and tallies, every chat's own model (`ConversationDao.modelOverrides`) and projects' default and
  helper models. A stored choice is never replaced.

New providers follow the same rule. Removing a provider removes its entry. Switching **List every model** off
starts from the stored choice, or from the seed when none was made; switching it on keeps the choice for later.

**Why 20:** the sheet showed whole lists comfortably at Anthropic's, OpenAI's or Groq's sizes; a home server or an
aggregator is where lists run to hundreds. Lists at or under it see no change at all.

## What it doesn't change

Nothing here changes a request. A chat whose model isn't one of your models keeps working and shows it ticked in
its provider's group. Favourites and recents list as before. The prompt cache invariants are untouched: the
choice only filters the sheet.

## Screens

Screenshot cases (rendered locally, never committed): `ModelPickerScreenshots` (feature/chat: `sheet-model-chosen`,
`sheet-model-only-default`, `sheet-model-search-other`, `sheet-model-list-failed`), `ModelBrowserScreenshots` (core/ui:
`model-browser`, `model-browser-filtered`, `model-browser-loading`, `model-browser-failed`) and
`settings-models-provider-picker-row` (feature/settings), with an aggregator listing 300 models.

## Tests

`PickerModelsTest` (core/model: threshold, seed sources and order, never replacing a choice, add/remove/show all,
the count, JSON compatibility), `PickerModelsStoreTest` (core/datastore: an old settings file reads and isn't
rewritten until a change), `PickerSeedTest` (core/data: a long list seeds with chats' and projects' models, a short
one stores nothing, removing a provider forgets its choice), `ModelBrowserTest` (core/ui: rows, search, filters,
free), `YourModelsPickerTest` (feature/chat: grouping, onlyDefault, the chat's model kept, offline listing, Other
models, its cap, Compare and Run with rules, the provider line).

## Not done

- Reordering your models: they follow the provider's list order.
- Price ranges as a filter: only Free; the catalogue's prices aren't shown per row in the browser.
