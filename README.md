# Project CobbleBrain

![Version](https://img.shields.io/badge/version-1.7.3-blue.svg)
![License](https://img.shields.io/badge/license-MPL_2.0-green.svg)
![Status](https://img.shields.io/badge/status-active-success.svg)

**AI powers dynamic and emergent Pokémon dialogue, but all gameplay actions, built-in dialogue, quests, and the Story Creator can be enjoyed offline!**

---

**Discord: join the official <span style="color:#3598db"><a href="https://discord.gg/cobblemon" target="_blank" rel="nofollow">Cobblemon server</a></span>, check mods-and-plugins → CobbleBrain.**

❗**Report Bugs and Submit Suggestions [here](https://docs.google.com/forms/d/e/1FAIpQLSddvxnQP-E2gUZYEmuqquldpSFkkhLScfkcNrCm-ZeMpjIRuw/viewform?usp=dialog)!**

Note: If you notice the Pokémon not forming memories/personalities as much in previous versions, check the first question in the FAQ.

## 📖 Table of Contents
- [About](#about)
- [Features](#features)
- [Visual Story Creator (Alpha)](#visual-story-creator-alpha)
- [Installation](#installation)
- [How to Play](#how-to-play)
- [Pokémon Actions](#pokémon-actions)
- [Karma System](#karma-system)
- [Raids](#raids)
- [Configuration](#configuration)
- [Usage Recommendations](#usage-recommendations)
- [FAQ](#faq)
- [Contributing](#contributing)
- [License](#license)
- [Contact](#contact)

---

## About
CobbleBrain is a mod that gives Pokémon a "brain," allowing them to think, talk, and interact dynamically with the world. It integrates artificial intelligence into gameplay, making your companions talk to you, react to battles, protect you from mobs, and even cook a delicious steak, all using your prompts.

Wild Pokémon can also interact with the player and the world, creating quests, remembering your actions, and reacting to how you treat their species.

With the built-in **Visual Story Creator**, players can make custom interactive quests, branching RPG campaigns, minigames and more!

You can also fully customize each Pokémon's personality through the built-in **Personality Editor**, allowing every companion to develop a unique identity.

---

## Features
- Pokémon can talk to the player and to each other autonomously.
- **Speech-to-Text (Voice Input):** Talk and give commands to Pokémon directly using your microphone (requires MCMti).
- Pokémon can perform actions such as attacking, building, excavating, cooking, repairing tools, growing plants, fishing, scouting, creating light, teleporting, and more.
- **Per-Action Customization:** Toggle each action individually and customize cooldowns to balance gameplay.
- Dialogue influenced by friendship, nature, past interactions, world conditions, and memories.
- Memory system that stores previous interactions.
- Pokémon Personality Editor for customizing Traits, Quirks, Likes, Dislikes, and other personality attributes.
- Wild Pokémon quests and karma system that react to your actions.
- Raid events triggered when Pokémon species become hostile toward you.
- Fully configurable AI prompts, gameplay settings, gameplay systems, and behaviors through the Mod Menu configuration screen.
- Supports cloud AI models (Google AI Studio, OpenAI, OpenRouter, Player2), local models via LM Studio and Player2, and Offline gameplay.
- Multiplayer compatible, with each player managing their own AI processing.

---

## Visual Story Creator (Alpha)

The Story Creator is an in-game editor with visual scripting (blocks) to build campaigns, quests and minigames integrated with Cobblemon.

The goal is to let any player create Pokémon stories/fan-games in a simple, familiar environment. The system also supports emergent AI narratives to generate dynamic lines and progression while keeping full script and direction control in your hands (AI usage is completely *OPTIONAL*, the editor works perfectly fine without AI features).

Access the editor in-game on the mod menu.

You can easily export your Project in-menu: just click **File** → **Export ZIP**, select the location where you want to export and you're done—your project will be zipped and ready to publish! For others to play your story, they just need to place your project inside the `cobblebrain/storypacks` folder, go to **'Play story'** and enjoy!

<details>
  <summary>⚠️ IMPORTANT NOTICE (ALPHA)</summary>

At the moment, since this is the first version of the creator (ALPHA), a lot of bugs and future adjustments are expected. Also, I **DO NOT** recommend testing the story creator on servers or worlds you care about, **ESPECIALLY** if it's a shared story, because there might be bugs and vulnerabilities that could cause damage to the world/server, and I won’t offer support to "undo" such effects, but rather to fix the bugs that cause these effects.

</details>

---

## Installation
1. Install **Minecraft** with **Fabric Loader** (or NeoForge).
2. Install **Cobblemon** and **Fabric API** (or NeoForge equivalent).
3. Download the latest version of **CobbleBrain** from the *Releases* tab, CurseForge, or Modrinth.
4. Place the `.jar` file into the `mods` folder.
5. (Optional) Install **MCMti** if you want Speech-to-Text (Voice Input) support.

---

## Usage Recommendations
- **Low-end PC / simple laptop** → Cloud AI (Player2, Google AI Studio, OpenRouter, etc...).
- **Powerful laptop with dedicated GPU** → Cloud AI or lightweight local models (4b–7b).
- **Moderate–high-end PC** → Cloud AI or robust local models (8b–12b).
- For local models, always prefer **quantized versions** (q4, q5, q8) to reduce RAM/GPU usage.

---

## How to Play

<details>
  <summary>1. Choose How to Play</summary>

  <details>
    <summary>Cloud Mode (Recommended)</summary>

Cloud mode uses external AI providers to process dialogue.

### Using Player2 (Recommended)

1. Install the [Player2 app](https://player2.game/) and create an account.
2. Run Player2.exe (the app).

Player2 includes a free amount of energy, which can be replenished daily using a spinner. You can also choose the AI model that best fits your needs. In general, more expensive models are smarter.

Here's a [Tutorial on YouTube](https://youtu.be/tPInNexUEmM)!

---

### Using Other Providers

1. Create an account with a provider (examples: Google AI Studio, OpenAI, OpenRouter).
2. Generate an API key from the provider's dashboard.
3. Choose a model (examples: `gemma-3-12b-it`, `gpt-4.1-mini`, `anthropic/claude-3.5-sonnet`).
4. Open the mod config Menu and fill:
   - `apiKey`: your generated key
   - `apiBaseUrl`: provider's official URL
   - `aiModel`: ID of the chosen model

Here's a [Tutorial on YouTube](https://youtu.be/i4OzYmMDzP0)!

  </details>

  <details>
    <summary>Local Mode</summary>

```
Local mode runs AI models directly on your computer using LM Studio or Player2. 
WARNING: LOCAL MODELS MAY CAUSE PROBLEMS IF YOU RUN/INSTALL MODELS THAT ARE TOO HEAVY.

**Steps:**  
1. Install LM Studio (https://lmstudio.ai, available for Windows, Mac, Linux).  
2. Open LM Studio and set up a folder for storing models.  
3. Download a model (examples: LLaMA, Mistral).  
   - 4b–5b models → lightweight, fast, good for simple dialogues.  
   - 7b–8b models → balanced, deeper responses.  
   - 12b+ models → complex, detailed dialogues, requiring significant RAM and GPU.  
4. Prefer quantized versions (q4, q5, q8) to reduce resource usage.  
5. Start the LM Studio server; it will show a local API address (e.g., http://localhost:port).  
6. Open the Config menu and set:
   - apiBaseUrl: local server address (Example: http://localhost:1234) 
   - aiModel: ID or name of the model running in the server
   - localApiProvider: "lmstudio"
```

  </details>

  <details>
    <summary>Offline Mode (No AI Required)</summary>

Play CobbleBrain without an AI connection.

Starting with version **1.4.0**, you can enable **Offline Mode** and **Offline Talk Mode** to enjoy an adapted gameplay experience without internet access or an AI provider.

While AI-powered conversations are unavailable, many gameplay mechanics continue to work, allowing you to interact with your Pokémon, use actions, complete quests, and enjoy the mod offline.

**How to enable it:**
1. Open the **Config Menu** by pressing **Y**.
2. Enable **Offline Mode**.
3. (Recommended) Enable **Offline Talk Mode** for Pokémon dialogue and reactions.

> **Note:** Using an AI provider is still recommended for the full CobbleBrain experience. Offline Talk Mode will continue to receive improvements and new features in future updates.

  </details>

</details>

<details>
  <summary>2. Interacting with Pokémon</summary>

- Use the command `/mpk <message>` to talk to your Pokémon.
- If `listenToChat = true`, any chat message can be interpreted by the AI.
- With **MCMti** installed and `enableStt = true`, hold down the <kbd>H</kbd> key to talk using your microphone and release to send your message.

</details>

<details>
  <summary>3. Customize the Mod</summary>

CobbleBrain is highly customizable and can be configured entirely in-game.

Press **Y** to open the configuration menu, where you can customize AI behavior, dialogue systems, gameplay mechanics, memories, actions, quests, and more.

### Recommended settings for new players:

- **Selected Language** — Changes the language used by the AI during conversations.
- **Instruct** — Defines how the AI should behave and respond. You can customize it to make Pokémon more serious, funny, emotional, roleplay-focused, or anything else you prefer.
- **Personality Editor** — Customize each Pokémon's Traits, Quirks, Likes, Dislikes, and other personality attributes through an intuitive in-game editor.

All settings include tooltips explaining what they do!

</details>

---

## Pokémon Actions

Use the action HUD to make all your Pokémon perform the chosen action or encourage Pokémon through chat to perform actions!  
Example: *Squirtle, defend me!* / *Bulbasaur, want to eat some berries I dropped?*

<details>
  <summary>Primary Type-based Actions</summary>

  These actions only work when the Pokémon has the right **primary** type.  
  Example: Charizard (fire, flying) can use cook, but Chandelure (ghost, fire) cannot.

  <details>
    <summary>Cook (Fire)</summary>
    Can cook food and smelt ores.  
    5% chance of item turning into charcoal.
  </details>

  <details>
    <summary>Grow (Plant)</summary>
    Grows tree saplings and crops.
  </details>

  <details>
    <summary>Repair (Metal)</summary>
    Repairs tools and weapons up to a certain durability threshold.
  </details>

  <details>
    <summary>Shift (Ghost)</summary>
    Transports the player to an alternate dimension.  
    Player becomes invisible, gains increased speed and jump height, but suffers from high weakness.
  </details>

  <details>
    <summary>Fish (Water)</summary>
    Pokémon can catch fish and other items from nearby water sources.
  </details>

  <details>
    <summary>Nightmare Aura (Dark)</summary>
    Creates a terrifying aura that frightens nearby creatures.
  </details>

  <details>
    <summary>Light (Electric)</summary>
    Creates a temporary light source around the Pokémon.
  </details>

  <details>
    <summary>Scout (Flying)</summary>
    Sends the Pokémon to scout the surrounding area.
  </details>

  <details>
    <summary>Teleport (Psychic)</summary>
    Teleports the player to a marked location using the Ping System. Press <kbd>G</kbd> to mark the location.
  </details>

  <details>
    <summary>Excavate (Steel)</summary>
    Digs and clears a tunnel through blocks, but each layer costs a fraction of the Pokémon's life, it stops automatically at 10% remaining life.
  </details>

</details>

<details>
  <summary>General Actions</summary>

  These actions work with any Pokémon!

  <details>
    <summary>Attack</summary>
    Pokémon attacks nearby mobs.
  </details>

  <details>
    <summary>Protect</summary>
    Pokémon targets hostile mobs nearest to the player. If none are found, it follows the player.
  </details>

  <details>
    <summary>Eat</summary>
    Pokémon eat edible items dropped on the ground. Some foods and berries may grant temporary effects.
  </details>

  <details>
    <summary>Buff</summary>
    Pokémon grants the player a positive status effect based on its primary type (e.g., regeneration, speed).
  </details>

  <details>
    <summary>Debuff</summary>
    Pokémon applies a negative status effect to nearby mobs based on its primary type (e.g., slowness, weakness).
  </details>

  <details>
    <summary>Rest (Sit)</summary>
    Pokémon rests in place and slowly regenerates health over time (configurable heal rate).
  </details>

  <details>
    <summary>Build</summary>
    Pokémon places blocks from a marked chest to construct structures.
  </details>

  <details>
    <summary>Idle</summary>
    Pokémon cancels all active commands and returns to its normal behavior.
  </details>

  <details>
    <summary>Song (Music)</summary>
    Perform an extended multi-track song with instruments and vocal singing, using pitch-adjusted Pokémon cries, Note Block sounds, and synchronized lyrics.
  </details>

</details>

---

## Karma System

Each Pokémon species tracks your behavior.

- Killing Pokémon or failing quests lowers karma.
- Helping Pokémon increases karma.

Karma influences how Pokémon react to you in future interactions.  
**To disable the karma system, go to the mod settings and turn off** `enable karma`.

---

## Raids

If your karma with a species becomes lower than -8, that species may organize a **raid**.  
A raid spawns multiple Pokémon that will attempt to defeat the player.

Worse karma = stronger raids.  
**To disable raids, go to the mod settings and turn off** `schedule raids`.

---

## Configuration

CobbleBrain can be configured directly in-game through the mod config menu screen. You can open it by pressing **Y** or typing `/cobblebrain openConfig` in chat.  
Advanced users can still edit the generated configuration files in the `/config` folder if needed.

The options below are grouped according to their category in the in-game Configuration Screen.

### AI Configuration (Client)

| Variable | Type | Description |
|--------------------------------|------|------------------------------------------------------------------------------------------------------------------------------------|
| `Preset Mode (presetMode)` | String | Selects a predefined configuration profile (Smart, Normal, Light, Offline, or Custom) to easily balance quality, token usage, and performance. |
| `apiKey` | List of Strings | The API key used for authentication with the AI system. It can be a Bearer token or a Google API key depending on the provider. |
| `aiModel` | List of Strings | The names of the AI models to use. Examples are gemini-2.5-flash, gemma-3-12b-it. |
| `apiBaseUrl` | String | The base URL of the API endpoint. Examples include OpenRouter (`https://openrouter.ai/api`), Google AI Studio (`https://generativelanguage.googleapis.com`), or a local LM Studio server. |
| `useChatEndpoint` | Boolean | Automatically includes '/v1/chat/completions' in the ApiBaseUrl address. Disable it if you are having trouble accessing your AI API. |
| `Custom API Provider (customApiProvider)` | String | The system uses the provider name to adapt messages for the correct provider. Officially supported providers: player2, lmstudio. |
| `temperature` | Double | Controls response randomness. |
| `OpenRouter Hint (aiProvider)` | String | A provider hint used for routing in OpenRouter. This is ignored when using other provider. |
| `reasoningEffort` | String | Defines the reasoning effort level for supported models. Options include high, medium, low, auto, or none. |
| `requestTimeoutSeconds` | Long | Defines the request timeout in seconds. Local models may require longer values. |
| `debugLogging` | Boolean | Enables debug logging for troubleshooting. Logs are stored in the cobblebrain/logs directory. |
| `keyRotation` | Boolean | Enables API key rotation when errors occur. Useful for handling invalid or expired keys. |
| `keyRotationTrigger` | List[Int] | List of HTTP status codes that trigger key rotation. Defines error conditions for switching keys. |
| `modelRotation` | Boolean | Enables model rotation when errors occur. Useful for fallback to alternative models. |
| `modelRotationTrigger` | List[Int] | List of HTTP status codes that trigger model rotation. Defines error conditions for switching models. |
| `Recent Memories Limit (maxInteractionSaves)` | Integer | The maximum number of recent conversation messages kept as short-term context, it helps the AI maintain conversation continuity. Higher values use more tokens and may increase response time. |
| `offlineMode` | Boolean | Enables Offline Mode. Disables AI requests and prompt building. |
| `offlineTalkMode` | Boolean | Enables generating responses locally via the offline dialogue system when sending messages. |

### Client Gameplay (Client)

| Variable | Type | Description |
|--------------------------------|------|------------------------------------------------------------------------------------------------------------------------------------|
| `selectedLanguage` | String | The language the AI uses for responses. Determines dialogue output language. |
| `psychicTranslation` | Boolean | When enabled, Psychic-type Pokémon may occasionally interpret another Pokémon's emotions or intentions during conversation, instead of translating them literally. |
| `Pokémon Conversation Radius (wildPokemonInteractionRadius)` | Double | Radius (2.0–30.0 blocks) in which nearby Pokémon can hear and join conversations. Higher values allow more Pokémon to hear you and be included in the conversation. |
| `Other Players Chat Distance (playerChatListenDistance)` | Integer | Distance in blocks (0–80) within which your Pokémon hear other players' chat messages (requires Listen To Chat on the world). Set to 0 (OFF) to ignore other players' chat. |
| `enableStt` | Boolean | Enables Speech-to-Text (STT) integration using Microphone Text Input (MCMti). Requires the MCMti mod to be installed. |
| `Hide Personality Notifications (hidePersonalityCreation)` | Boolean | Hides chat notifications when a Pokémon's personality or traits are discovered or evolve. |
| `Manual Action Navigation (manualActionNav)` | Boolean | When enabled, use B/V to navigate actions and Z to execute. When disabled (default), hold Z to scroll actions with the mouse wheel and release to execute. |
| `Action HUD Position (actionHudAnchor)` | String | Selects the screen anchor position for the Pokémon Action HUD. |
| `Action HUD X Offset (actionHudOffsetX)` | Integer | Fine-tunes the horizontal pixel position of the Action HUD. |
| `Action HUD Y Offset (actionHudOffsetY)` | Integer | Fine-tunes the vertical pixel position of the Action HUD. |
| `Show Controls (showActionHudControls)` | Boolean | Shows or hides the keybind control hints below the Action HUD. |

### Game and Interactions (Server)

| Variable | Type | Description |
|--------------------------------|------|------------------------------------------------------------------------------------------------------------------------------------|
| `Needs Pokémon Translator (needsPokemonTranslator)` | Boolean | When active, Pokémon speak normally if the player has the Exp Share equipped on themselves. If not equipped, the Pokémon speak like animals. This setting takes priority over 'outputDialogue' and 'outputCanonLanguage'. |
| `allowClientPersonalityEditing` | Boolean | If enabled, players can use the Personality Editor to manually edit their Pokémon's personality. When disabled, the editor becomes read-only. |
| `Allow Client Prompt Customization (allowCustomClientPrompt)` | Boolean | Allows clients on the server to use their own custom instruct and player description. If disabled, the server enforces default instructions and ignores custom player descriptions. |
| `listenToChat` | Boolean | Enables listening to regular player chat. If disabled, the AI ignores non-command messages. |
| `dialogueInChat` | Boolean | Shows generated dialogue directly in the chat. This makes Pokémon conversations visible to players. |
| `chatbubbles` | Boolean | Enables chat bubbles above characters. Dialogue will appear visually instead of only in text chat. |
| `Show Hunger (showHunger)` | Boolean | When enabled, Pokémon hunger/fullness information is shown to the AI. When disabled, hunger info is hidden and a rule is added so Pokémon only discuss hunger if the player explicitly asks. |
| `spontaneousDialogueChance` | Double | Sets the chance of spontaneous dialogue. Pokémon may speak randomly during idle moments. |
| `wildPokemonTalkChance` | Double | Sets the chance of wild pokemon to participate in dialogue, not generate new ones. Wild Pokémon may speak randomly during ongoing dialogues. |
| `wildQuestChance` | Double | Set the chance for a Pokémon to start a quest when you have a dialogue with wild Pokémon. The quests can be of the type BATTLE, ITEM, or ADVICE. |
| `Pasture Pokémon Dialogue (enablePasturePokemonDialogue)` | Boolean | Allows up to 7 nearby Pokémon from your Pasture Blocks to join conversations (dialogue, friendship, memories, and personality; actions remain disabled so they stay in the pasture). |
| `lowTokenMode` | Boolean | Reduces world information sent to the AI. This helps conserve tokens and lower usage costs. |
| `scheduleRaids` | Boolean | Determines if raids can be created in the world. Raids can happen when your karma with a species falls below -11. |
| `forceOfflineMode` | Boolean | Forces Offline Mode for all players connected to this world. |
| `disableWelcomeMessage` | Boolean | Disables the CobbleBrain welcome message shown when players join. |
| `allowPokemonPVP` | Boolean | Allows Pokémon to attack other players’ Pokémon. Disabling prevents player-versus-player battles. |
| `allowPokemonPVE` | Boolean | Allows Pokémon to attack mobs in the world. Exceptions include tamed mobs and non-aggressive tagged mobs. |
| `enableKarma` | Boolean | Enables karma gain/loss and karma-based mechanics. If disabled, stored karma values stay unchanged and karma-based rewards/raids are turned off. |
| `dialogueOnDamage` | Boolean | Makes Pokémon speak when someone is hurt. Dialogue is triggered by damage events. |
| `dialogueOnBattle` | Boolean | Makes Pokémon speak during battle events. Dialogue reflects combat situations. |
| `decreaseFriendship` | Boolean | Dialogue can decrease friendship with players. Used for negative interactions. |
| `increaseFriendship` | Boolean | Dialogue can increase friendship with players. Used for positive interactions. |
| `showFriendship` | Boolean | Displays friendship values in chat. Players can see relationship changes. |

### Customize AI & Profiles (Client)
*Manage AI instructions, trainer personas, capabilities, and custom output formats across multiple saved profiles.*

| Variable | Type | Description |
|--------------------------------|------|------------------------------------------------------------------------------------------------------------------------------------|
| `Player Name (preferredName)` | String | How Pokémon should call you in dialogue. |
| `Trainer Lore & History (playerAbout)` | List of Strings | A dedicated description of the player/trainer. Shapes how the AI and Pokémon perceive your character, appearance, habits, or backstory. |
| `AI Prompt & Guidelines (instruct)` | List of Strings | The Instructs as a whole works as a global prompt. Defines how the AI or Pokemon behave, think and responds. Each instruct (item on the list) shapes how the response is sent. |
| `Recommended Output Format (useDefaultOutput)` | Boolean | ON: Uses the Recommended dynamic output format configured by the capabilities below. OFF: Switches to Custom raw output format (for advanced users). |
| `Custom Output (outputFormat)` | String | Editable inside Customize AI & Profiles when Recommended Output Format is OFF (for advanced users). |
| `Enable Dialogue (outputDialogue)` | Boolean | Enables the Pokémon to generate natural language dialogue, allowing them to dialogue with the player. |
| `Enable Actions (outputActions)` | Boolean | Enables Pokémon to perform specialized actions based on the situation or player command. |
| `Enable Friendship (outputFriendship)` | Boolean | Enables the AI to manage and update friendship levels based on your interactions. |
| `Enable Memories (outputMemories)` | String | Controls memory creation: OFF, AVERAGE (records significant moments), or HIGH (always records a memory every conversation with Pokémon, consumes more tokens/processing). |
| `Enable Recap (enableRecap)` | Boolean | Enables the automatic Recap System to continuously track story events and companion observations. |
| `Enable World Context (outputWorldContext)` | Boolean | Provides the AI with information about the current environment (time of day, biome, etc.). |
| `Max Notable Blocks (maxNotableBlocks)` | Integer | Limits the number of highest-scoring notable blocks sent in the world context prompt (0 = disabled, max 20). |
| `Max Dropped Items (maxNearbyItems)` | Integer | Limits the number of dropped ground item types sent in the world context prompt (0 = disabled, max 20). |
| `Enable Mobs Context (outputMobsContext)` | Boolean | Gives the AI awareness of nearby non-Pokémon entities. |
| `Enable Quests (outputQuests)` | Boolean | Enables the automated quest system, allowing Pokémon to offer tasks and rewards. |
| `Enable Trait Creation (enableTraits)` | Boolean | If enabled, the AI will automatically generate and evolve Traits and Quirks for your Pokémon. |
| `Max Pokémon Likes (maxPokemonLikes)` | Integer | Maximum number of likes the Pokémon can discover and develop (0-30). |
| `Max Pokémon Dislikes (maxPokemonDislikes)` | Integer | Maximum number of dislikes the Pokémon can discover and develop (0-30). |
| `Enable Guaranteed Catch (outputGuaranteedCatch)` | Boolean | Enables wild Pokémon to be convinced via dialogue to join you with a 100% capture rate. |
| `Show Hunger (showHunger)` | Boolean | When enabled, Pokémon hunger/fullness information is shown to the AI. |
| `Psychic Pokémon Translation (psychicTranslation)` | Boolean | When enabled, Psychic-type Pokémon interpret emotions or intentions during conversation. |
| `Pokémon Language (outputPokemonLanguage)` | Boolean | When enabled, Pokémon speak in their own species language (saying their names) instead of human speech. |

### Actions Manager (Server)

| Variable | Type | Description |
|--------------------------------|------|------------------------------------------------------------------------------------------------------------------------------------|
| `actionSettings` | Object | Per-action settings allowing individual enabling/disabling for players and AI, and custom cooldowns/parameters (cook, grow, repair, shift, fish, nightmare, light, scout, teleport, attack, protect, eat, buff, debuffEnemy, excavate, build, rest/sit, idle, song). |

### Pokémon Memories (Server)

| Variable | Type | Description |
|--------------------------------|------|------------------------------------------------------------------------------------------------------------------------------------|
| `Enable Memories (outputMemories)` | String | Controls memory creation: OFF, AVERAGE (records significant moments), or HIGH (always records a memory every conversation with Pokémon, consumes more tokens/processing). |
| `maxStoredMemories` | Integer | Maximum stored memory size per Pokémon in jsonl files. |
| `maxRelevantMemories` | Integer | Maximum relevant memories retrieved and sent in the prompt. (Local Retrieval) |
| `Favorite Memory Slots (favoriteMemorySlots)` | Integer | Number of favorite memory slots added as extra prompt context. (Local Retrieval) |
| `AI-Driven Memory Retrieval (enableAiMemoryRetrieval)` | Boolean | Enables sending candidate memories directly to the AI in the prompt under [CANDIDATE_MEMORIES], allowing the LLM model to select and reference relevant past memories naturally. (AI-Driven Retrieval) |
| `Base Candidate Memories (baseCandidateMemories)` | Integer | Base number of candidate memories retrieved for initial search. Increases dynamically based on active party size. (AI-Driven Retrieval) |

### Experimental (Server)
> **Warning:** These options may cause unexpected effects on the mod or the world, use with CAUTION.

| Variable | Type | Description |
|-----------------------------|------|------------------------------------------------------------------------------------------------------------------------------------|
| `Monolith Mode (Legacy) (monolithMode)` | Boolean | NOT RECOMMENDED. Sends dialogue, memories, traits, quirks, quests, and state updates bundled into a single monolithic prompt, the old way before the optimized pipeline. Significantly increases response latency and may degrade AI response quality. |
| `Shared Trainer Pokémon Dialogue (experimentalSharedPokemonDialogue)` | Boolean | [EXPERIMENTAL] Lets active Pokémon of nearby trainers talk together in a single shared conversation (the first player's AI generates dialogue, then each trainer runs their own Stage 2 for friendship/memories/traits). Requires: Optimized Mode ON, Allow Custom Client Prompt OFF, and Allow Client Personality Editing OFF. |
| `characteristics` | List of Strings **(Legacy)** | list to define characteristics of a specific Pokémon for the AI. Format: `<pokemonName>: <text>` |
| `Wild Pokémon Hostility (wildPokemonCanBeHostile)` | Boolean | Allows wild Pokémon to use the hostile action (H) to target and attack players. |
| `Hostile Damage Multiplier (hostileDamageMultiplier)` | Float | Multiplies physical damage of wild Pokémon executing H and creatures generated in Raids (0.10x to 5.00x). |
| `Enable April Fools Actions (outputApril1)` | Boolean | Activates special 'April Fools' actions (e.g nuke, imaginary technique). Most actions are destructive. Only enable this if you want chaos! |

---

## FAQ

<details>
  <summary>Why does it seem like the Pokémon isn’t making any more memories/personality?</summary>
  This is an intentional improvement! With Optimized Pipeline Mode, the AI updates memories, personality, and other systems only when actually necessary, instead of forcing updates on every single message.<br>In older versions, triggering everything constantly caused far more redundancy and hallucinations.
If you prefer the legacy behavior, you can disable 'Optimized Pipeline Mode' in the settings (though responses may become slower or worse in quality).</details>

<details>
  <summary>Pokémon are not responding. What should I check?</summary>
  Enable <b>Debug Logging</b> in the mod settings, send another message using <code>/mpk</code>, then check:
  <br><br>
  <code>cobblebrain-ai/logs</code>
  <br><br>
  Most issues are caused by:
  <ul>
    <li>Invalid API key</li>
    <li>No provider credits</li>
    <li>Incorrect model name</li>
    <li>LM Studio server not running</li>
  </ul>
</details>

<details>
  <summary>Pokémon responses are too slow. Why?</summary>
  Response speed depends on model size, provider traffic, internet connection and prompt size.
  See the question below to learn how to speed up responses.
</details>

<details>
  <summary>How can I reduce AI costs and token usage?</summary>
  <ul>
    <li>Enable Low Token Mode</li>
    <li>Disable "unnecessary" AI Capabilities</li>
    <li>Use smaller models</li>
    <li>Shorten custom instructions</li>
  </ul>
</details>

<details>
  <summary>What are Key Rotation and Model Rotation?</summary>
  Automatically switches to another API key or model when the current one fails or reaches its limit.
</details>

<details>
  <summary>How do I change Pokémon behavior?</summary>
  Edit the <b>Instruct</b> setting inside the AI Prompt category.
  You can add, remove or modify instructions to change Pokémon personalities and behavior.
  To change the behavior of a specific Pokémon, open the Pokémon Personality Editor. The old Characteristics setting is now marked as Legacy.
</details>

<details>
  <summary>Can I talk to my Pokémon using my voice? How do I set it to my language?</summary>
  With the optional <b>MCMti</b> mod installed and <b>enableStt</b> enabled, you can use Speech-to-Text to talk and command your Pokémon using your microphone. Just hold down the <kbd>H</kbd> key to talk and release it to stop recording.<br><br>To set it to your language, go to the MCMti settings and change the Language setting to the language you want in the Locale Code format (e.g., <code>pt-br</code>, <code>en-us</code>...).
</details>

<details>
  <summary>How do I make Pokémon use canon Pokémon language?</summary>
  Enable <b>Needs Pokémon Translator</b>.
  When enabled, players need an EXP Share to understand Pokémon language.
</details>

<details>
  <summary>How do I change server settings?</summary>
  Settings marked with <b>(SERVER)</b> must be edited directly inside <code>config/cobblebrain.json5</code> on the server.
</details>

<details>
  <summary>Can I play without an AI or internet connection?</summary>

Yes. Since **v1.4.0**, CobbleBrain includes **Offline Mode** and **Offline Talk Mode**, allowing you to play without an AI provider or an internet connection.

Offline Mode keeps many gameplay mechanics available, while Offline Talk Mode lets Pokémon communicate using built-in dialogue and world-aware reactions.

For the best experience, however, using an AI provider is still recommended.

</details>

<details>
  <summary>Does the mod collect personal data?</summary>
  No. CobbleBrain only sends prompts to the AI provider you choose and receives responses back.
</details>

<details>
  <summary>Can I use CobbleBrain on multiplayer servers?</summary>
  Yes. It is recommended that each player uses their own AI provider instead of sharing a single AI instance.
</details>

<details>
  <summary>Found a bug, suggestion, or need help?</summary>

<b>Bug reports & suggestions</b><br>
Please use the <a href="https://docs.google.com/forms/d/e/1FAIpQLSddvxnQP-E2gUZYEmuqquldpSFkkhLScfkcNrCm-ZeMpjIRuw/viewform?usp=dialog" target="_blank" rel="nofollow">CobbleBrain Feedback Form</a>.
<br><br>

<b>Need support?</b><br>
Enable <b>Debug Logging</b> first, then ask for help in the CobbleBrain support thread and include your logs whenever possible.
<br><br>

To find the support thread:
<br>1. Join the official <span style="color:#3598db"><a href="https://discord.gg/cobblemon" target="_blank" rel="nofollow">Cobblemon Discord server</a></span>
<br>2. Go to the <b>content-help</b> channel
<br>3. Search for <b>"CobbleBrain"</b>

</details>

---

## Contributing
- Open *issues* for bugs or suggestions.
- Read [CONTRIBUTING.md](./CONTRIBUTING.md) before submitting code.

---

## License
This project is licensed under the **MPL 2.0 License**. See [LICENSE](./LICENSE).

---

## Contact
Reach me via the email available in my GitHub bio.
