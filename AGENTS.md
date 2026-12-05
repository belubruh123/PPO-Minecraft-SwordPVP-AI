# SwordAI: the rules for any AI agent working here (Claude, Gemini, any other)

SwordAI is a Fabric mod: one neural network plays Minecraft 1.9+ sword PvP. The goal is to **win rounds against real
people**. Read this file and the last 10 lines of `RUNS.md`. Nothing else is required reading.

## 1. The scoreboard
1. The user's real duels are the truth.
2. The training stand-in is **rounds won in a head-to-head against the installed network, over at least 200 rounds**.
   Fewer rounds than that is noise.
3. Everything else (technique %, bot win rates, reward curves, dashboard numbers) only helps with diagnosis. It never
   decides anything. Bots mislead: a network that beat every bot lost every round to people (15 Nov).

## 2. Before touching code: name the literal problem
Write three plain lines first:
- **What** it does wrong, seen in a real lost round (when it happened, what it did).
- **Why**, the literal cause. Ask these in order and stop at the first yes:
  1. Can it **see** it? Does the observation even hold that information?
  2. Can it **do** it? Do the action space, timing or lag make it impossible?
  3. Does it **meet** it in training? Do its opponents behave like the people it loses to?
  4. Does **winning** reward it? If doing it does not win more rounds, it may not be wrong.
  5. Can it **remember** it? Some timing needs memory or more capacity.
  6. Is it a **bug** in recording, replay, sync or lag?
- **Fix** that thing. The fix changes the structure: the inputs, actions, opponents, memory, or a bug.

If you cannot write the "why" in one sentence, you do not understand the problem yet. Watch more real rounds before
changing anything.

## 3. Banned: these caused 125 runs of going in circles
- **New reward terms, or reshaping the reward.** The reward is fixed: win or loss, plus a small health-difference term.
- **Hand-coded rules, guards or overlays** that press keys over the network.
- **Tuning numbers to chase a metric.** A number changes only when you can write why the old value is literally wrong
  (for example "longer than a round"). Never change a number twice for the same problem. If one change did not fix
  it, the problem is not that number.
- **Bots that script one technique**, and drills built around one technique.
- **New documents**: no handoffs, checklists, plans, per-run reports or problem lists. History is one line in `RUNS.md`.
- **One-off analysis scripts in `tools/`.** Write them in the scratchpad and throw them away.

## 4. The long-running loop
- Training runs unattended: `start-training.cmd` starts it, the watchdog restarts crashes, `stop-training.cmd` stops
  it. Do not watch it. One check every 6 hours: a one-line reply unless the run is 24 h+ old.
- **One run = one structural change, trained at least 24 hours before it is judged.** No edits mid-run. Stop early only
  on a crash, or a collapse (under 30% of rounds against the installed network after 6 hours).
- **Judge** with the head-to-head (section 1). Better means more rounds won, beyond the noise. Then the user tests it
  on people. Only the user decides on an install.
- **Log** one line in `RUNS.md`: date, the change, the literal problem it fixes, and the result.
- **Status in one command** (don't read the big logs):
  `grep -a "^===\|ROUNDS WON" run/school-checks.log | tail -12`. The flag files in `run/swordai/school/` say what
  mode training is in (`distill`, `rules-off-check`).
- **After 3 runs without improvement, stop changing things.** Watch real lost rounds again and question the premise:
  is this even what loses rounds? Deleting code is a valid next run.

## 5. Keep it small
- A change should leave the code the same size or smaller. If you add 100 lines, delete 100.
- If you cannot explain the change in one sentence to someone outside the project, do not make it.
- Reports to the user are short: what changed, the result, the next step. No process detail, no usage talk.
- Use subagents only for real work (a rewrite step, a deep diagnosis). Never use them for monitoring or reviews.

## 6. Never
- Install a network the user did not approve. Back up the installed one first.
- Train while the user's own Minecraft is open (both run about 30% slower).
- Delete `run/`. It holds the checkpoints and the recorded real rounds, and it is not in git.
- Commit secrets: the GitHub repo is public.

## Where things are
- `docs/DESIGN.md`: how strong RL systems are built, and this project's rewrite plan. Read it before structural work.
- `docs/LESSONS.md`: hard facts learned from runs 1-125. Check it before repeating an old idea.
- `docs/reference/PVP-TECHNIQUES.md`: PvP vocabulary (T1, C3...) for describing rounds. Reference only: the network
  learns techniques by winning, not from this file.
- `core/` holds the pure-Java network, PPO and fight model, with tests (`gradlew :core:test`). `src/` holds the
  Minecraft side: sessions, arena server, mixins.
- `tools/`: training start/stop and watchdog, the head-to-head (`schoolcycle.sh`, `net-check.sh`, `bench-run.sh`),
  real-duel reading (`duels.py`, `duel-hits.py`), the dashboard (`tools/dashboard`, http://localhost:8765),
  `install-school.sh` (puts a network into the user's profile, with a backup first) and `install-watchdog.ps1` (the
  Windows task that runs `watchdog.sh` every 10 minutes; it expires after 7 days, so re-run it).
- Shell scripts must keep LF line endings: edit them with Edit or sed, never Python text mode.
- The full old history (EXPERIMENTS.md, PROBLEMS.md, the old SOPs) is in the git tag `backup-before-cleanup-2026-11-18`.

## The user's goals now (19 Nov)
A big jump in four skills, judged by rounds won and the user's real duels (`tools/bench.py` technique rates only help
with diagnosis):
1. **Starting combos** (T3, T4 in `docs/reference/PVP-TECHNIQUES.md`).
2. **Holding combos** once started.
3. **Countering every kind of crit**: crit spam, jump-in crits, double crits.
4. **After its own punish crit, keep critting back until the opponent misses** (T1c and onward). This reverses the
   user's 15 Nov ask ("no crit back after its punish crit"); the 19 Nov ask is the one in force.

Get them through structure (`docs/DESIGN.md` section 4: distill the rules, fixed reward, league of opponents with
replays of real players, memory), not new rules, rewards or drills.

## Current state (keep this section to a few lines; update it, don't append)
- **Stage 1–4b PASSED (Runs 128–133):** Distilled all rules away (`Run 128`), fixed-reward league + sim-to-real (`Run 130`: `38–9`), 128-unit GRU + Exploiter (`Run 131`: `31–10`, `1.47×` hits), lagged 5-tick VPT IDM + Human-KL RL Challengers (`Run 132`: `89% vs 77%`, beat HT3), Stage 4b mid-air W-release crit fix (`Run 133`: `21–2`, `1.73×` hits, crits taken halved `31%->17.0%`). Frozen anchors `run129.bin`–`run133.bin` saved in `run/swordai/anchors/`.
- **Stage 5 PASSED LANDSLIDE (Run 134, 27–29 Nov, `stage5-run134-31h.bin`, `f6097f5`):** 31.1 h check `83.3% vs 75.0%` (`z +2.24`); **29 Nov clean live verification: `52–0` UNDEFEATED (`100.0%` closed WR, `28–0` sets across 32 humans, `1.58×` hits, `2.0%` whiff, `2.7%` uncharged, `0.2%` dblclick, `0` lost-track)**. Permanent frozen `anchors/sword-master.bin` & `baseline.bin` (`520+` real duels banked).
- **Stage 6 PASSED (Run 140, 30 Nov–1 Dec, `stage6-run140-25h.bin`, `anchors/smp-core-run140.bin`):** 25.0 h (`u=7624`, `8,949` rds, `0` crashes) -> **211-pair (422-rd) dual-kit check PASSED: A `163/211 (77%)` vs `52–0` B `124/211 (59%)`, `z +4.4`** (SMP **`90/104 = 87%` vs `45/104 = 43%`, `z +6.4`**, `aim 88.7%`, `whiff 2.3%`, `sw=188/0pan` ZERO hotbar panic, `sh=38%[avg 8.3t, 431blk]` ZERO flicking, `OOD=0.000000`; Pure Sword `73/107` vs `79/107`, `z -1.1`). X-Ray caught remaining active-switch gap (`axBrk=0, gap=3, pot=4` at play temp: missing `slot.useHold` cancelled mid-bite Gaps, throttled `MoveSearch` had 1/64th PPO gradient).
- **Stage 7 (Run 145, 2 Dec, `anchors/smp-stage7-run145.bin`):** Passed 217-pair check (`79.3% vs 54.8%`, SMP `89.5%`) but 2 Dec 21:30 real-server playtest (`19` duels) exposed 5 real gaps: `0` mid-fight switches off Sword at play-temp (`+3.68 holdBias`), offhand-Steak right-clicking on Pot-PvP (`7.6%`), `P(JUMP|1-block ledge)=0.0%`, Instant Health crutch instead of True SMP buffs, and scripted `MoveSearch` macro over-engineering.
- **Stage 8 v1 (Run 146, 2–3 Dec, `archive-stage8-run146-6h/`):** Pure zero-macro PPO from `52–0` hit absorbing collapse at 6 h (`u=7136`, `1,996` rds): `sw=100.0%` (`axBrk/gap/pot/prl/wb=0%`), `offStk=411–987` (`16.4%` at `T=0.65`), `1-block ledge JUMP=0.0%` (`ldgJmp=2/870`), `PURE_SWORD_DRIFT=4.241`. 6h X-Ray proved 5 literal structural causes: `CAPS_HOTBAR=0.05` crushed switches, `52–0`'s `-13.9` flat `JUMP` & `-7.0` uncharged `ATTACK` & `+6.0` head-lock blocked non-Sword/ledge exploration, `USE_ITEM` was blind to offhand Steak vs Shield (`arUse` lacked offhand + `POT_PVP` reset `food=20`), close `3–5b` spawns punished pre-fight buffs, and dropping `priorKl` on Sword-holding ticks corrupted `52–0`.
- **Stage 8 v2 (Run 147, 3 Dec, `archive-stage8-run147-6h/`, `u=7164`, `2,085` rds):** Solved `1-block LEDGE JUMP` (`0%->81.9%`), `PotPvP offhand Steak USE` (`16.4%->0.3%` at `T=0.65`), cut `PureSword KL` `1.31->0.72`, `Axe ATK=99.7%`, `OOD=0.000000`. Active items still collapsed `sw=100%` due to missing `ClientboundSetHeldSlotPacket` client sync + `-2.6` consumable `USE=0` bias + tick-0 Sword switching during Start-In-Hand.
- **Stage 8 v3 COMPLETED & PLAYTESTED (Run 148, 3–4 Dec, `archive-stage8-run148-24h/`, `471A761CEE20`, `u=8123`, `8,491` rds):** 205-pair 3-way check: Pure Sword `73.1% vs 73.1%` (`z=0.00`), True SMP `68.0% vs 29.3%` (`z=+4.74`, `ldgJmp=92.2%`), Pot-PvP `24.4%` (`offStk=16,712`, `axBrk/gap/wb=0`). 4 Dec 22:49 live server playtest (`20` duels): Pure Sword **`10–1`** (`myUse=0.0%`), while SMP/Pot out-meleed humans (`49–27`, `30–17`, `37–26`) yet lost to Axe-breaks, Pearls, foot-aimed Splash Pots, Gaps, & offhand-Steak right-clicks.
- **Stage 9 IN PROGRESS (Run 153, Stage 9 v5, 5 Dec, `league-stage=9`, warm-start `52–0` `sword-master.bin`, zero play-time rules):** DeepMind Fading Pointer Kickstarting (`SkillKickstart.java`, `0.45 -> 0.00` over ~7.5 h on `HOTBAR_SLOT` & `INVENTORY` ONLY, pure human-observable inputs, `0.0` on Pure Sword, `16.5+` h pure RL after fade) + Annealed `SkillShaping` (`1.0 -> 0.35`) + `HOTBAR_REV_KL=0.004` + Zero-Leak Offhand Gate (`0.00%` Pot-PvP Steak right-click).
- **User's Stage 9 Skill Checklist (5 Dec — keep across compaction):**
  1. **Pearl escape & Gapple** (retreat calmly, no spinning) + **Pearl chase** when healthy & opponent far.
  2. **Adaptive Buffs:** splash/drink **Strength, Speed, Fire Res** when missing (never panic-Strength at low HP).
  3. **Shield break with Axe** at realistic human reaction (`150–200 ms`, neither sluggish nor superhuman), then snap back to Sword.
  4. **Cobweb** (trap opponent + self-trap & heal) + **Solid Blocks** (path-blocking) + **Retreat-first `E` Backpack Refill**.
  5. **Heal / Food / Fight Priority (offhand Gap/Steak + Splash Pots):**
     - **Low HP & opponent near:** prioritize **Splash Heal** (staring down at feet) over food/Gapple — never right-click offhand Steak in melee.
     - **High HP & opponent far & missing Gap effects (Absorption/Regen):** eat **Gapple**.
     - **Low hunger & opponent far:** eat **Steak**.
     - **Otherwise:** mainly **fight with Sword** until down a couple hearts, then Splash Heal.
- **Installed in the user's game:** Stage 8 v3 Run 148 (`stage8-run148-24h.bin` `471A761CEE20` + `49b4bea` `swordai-0.16.0+1.21.11.jar` `9F26B27719BC`, zero rules) installed & SHA-256 verified on `DRL AI` (`4 Dec 22:43`; Run 145 backed up to `DRL AI/swordai/backup-stage7-run145-20261204-2243/`, `52–0` Run 134 at `DRL AI/swordai/backup-52-0-run134-20261202-2130/`).

## This machine
- Windows, 16 GB RAM (about 13 GB usable, often under 1.5 GB free): only training and the agent should be open.
- JDK for Gradle: `C:\Users\jerem\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2` (set JAVA_HOME). Don't build while
  the dev client runs. Python: `C:\Python38\python.exe`. Shell scripts run in Git Bash.
- Dev client: run folder `D:\swordai\run`. Drive it by writing `/swordai` commands to `run\swordai\inbox.txt`; its log
  is `run/school-client-live.log`. `/swordai school` trains, `/swordai school check` is the paired check.
- The user's own game: Modrinth profile `C:\Users\jerem\AppData\Roaming\ModrinthApp\profiles\DRL AI`. Its
  `logs/latest.log` holds the real-duel lines (`tools/duels.py`).
