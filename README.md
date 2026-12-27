# CartTrain

Real trains out of vanilla minecarts, for Paper servers. Link carts with a chain, feed the furnace with coal and ride at up to 36 blocks per second, with switches and crossings that do what you expect. Players need no mod and no resource pack.

## Building a train

- **Link:** hold a chain (any kind), click a cart, then the one next to it. Each link uses one chain. Shears take a cart out and give the chain back.
- **Engine:** a train that moves on its own power needs a **furnace minecart** and a **chest minecart with coal** in it. Every other kind of cart can be linked too.
- **Fuel:** coal, charcoal and blocks of coal, in the chest or by clicking the furnace with them in hand. The chest cart shows a heap of coal that goes down as it burns. The faster the train, the more it burns: with one furnace, a coal takes it 80 seconds at 8 blocks per second and 8 seconds at 36. Out of fire, it slows down and stops.
- A train has up to 12 carts. With no engine it rolls like normal carts do, on powered rails and slopes.

## Driving

| Key | On board |
| --- | --- |
| W | speeds up while held; from a standstill, the train leaves the way you look |
| S | brakes while held |
| neither | the train holds its speed |
| A / D | left or right at the next switch |

The action bar shows the speed, the coal left, how long the fire already lit lasts and the ways of the next switch.

## Running on its own

Click the furnace and the train leaves, away from you. Click again and it stops. Sneak and click to change the speed it runs at by itself: 25, 50, 75 or 100% of the top speed. It keeps the chunks around it loaded while it runs, and goes on after a server restart.

A passenger who touches neither W nor S does not change it, so a train can serve as a metro line.

## Rails

| Rail | What it does |
| --- | --- |
| Lit powered rail | speeds the train up. At the end of the line, it sends a train that runs on its own back |
| Unlit powered rail | a stop: the train brakes ahead of it, halts on its center and leaves when the rail is lit. With W held it only slows down |
| Lit activator rail | turns off the furnace of a train that runs on its own |
| Detector rail | works as usual, at any speed |
| Rail with track on 3 sides | a switch. The passenger chooses with A and D; with nobody driving, the lever or redstone next to it decides |
| Rail with track on 4 sides | a crossing: straight on, always |

A train slows down by itself before curves, slopes, stops, other carts and the end of the track. A switch can still be changed until the first cart is on it.

## Commands

`/train` (alias `/trem`) explains the trains in the game. With the permission `carttrain.admin` (operators by default):

- `/train list`: every train, where it is and how much coal it has
- `/train speed 36`: top speed, in blocks per second (4 to 60)
- `/train curve 20`: highest speed in curves. At the top speed or above, the trains do not slow down for them
- `/train brake 6`: how much speed it loses per second when braking. Lower is softer, over a longer way
- `/train fuel 1`: how fast coal burns. 2 is twice as much, 0.5 half, 0 none

They are kept in `plugins/CartTrain/config.yml`, with `max-cars`.

The texts are in English and Portuguese, following the language of each player's game.

## Requirements

- Paper 26.3. The plugin moves the carts through the server's own classes, so another Minecraft version needs a new build.
- Nothing on the players' side. The plugin was tested with Java clients. Bedrock players through Geyser were not tested.

Put `CartTrain.jar` in `plugins/` and restart the server.

## Known limits

- Two trains on the same track do not crash into each other: the one behind waits.
- Minecarts that are not linked keep the behavior of the game.
- At high speed, a switch changed too close to the train is not taken if it would mean a sharp curve.

## Building

With JDK 25 and a Paper 26.3 server that has started once:

```sh
PAPER=/path/to/server ./build.sh
```

## License

MIT. The code was written with an AI assistant (Claude).
