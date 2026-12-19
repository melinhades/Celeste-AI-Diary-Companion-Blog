// Windows only. Run via compare.js with a local, trusted vanilla game install.
// No game entry point, graphics device, save slot, or mods are initialized.
using System;
using System.Globalization;
using System.IO;
using System.Reflection;
using System.Runtime.CompilerServices;
using Microsoft.Xna.Framework;
using Celeste;
using Monocle;

class Reference {
    static void Main(string[] args) {
        CultureInfo.CurrentCulture = CultureInfo.InvariantCulture;
        string orig = Path.Combine(args[0], "orig");
        var fna = Assembly.LoadFrom(Path.Combine(orig, "FNA.dll"));
        var game = Assembly.LoadFrom(Path.Combine(orig, "Celeste.exe"));
        // The installed FNA version may be newer than the game's compile-time reference.
        AppDomain.CurrentDomain.AssemblyResolve += (sender, e) => {
            if (e.Name == game.FullName) return game;
            if (new AssemblyName(e.Name).Name == "FNA") return fna;
            return null;
        };
        Console.Error.WriteLine("{0}, {1}", game.GetName(), fna.GetName());
        Compare(args[0]);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    static void Compare(string root) {
        // Tracker normally scans the entry assembly. Give the isolated actor only
        // the collision lists it needs, with four test surfaces around the origin.
        Tracker.Initialize();
        Tracker.StoredEntityTypes.Add(typeof(Solid));
        Tracker.StoredEntityTypes.Add(typeof(JumpThru));
        var scene = new Scene();
        var solids = scene.Tracker.Entities[typeof(Solid)];
        solids.Add(new Solid(new Vector2(-17, -40), 1, 40, true));
        solids.Add(new Solid(new Vector2(16, -40), 1, 40, true));
        solids.Add(new Solid(new Vector2(-16, -41), 32, 1, true));
        solids.Add(new Solid(new Vector2(-16, 0), 32, 1, true));
        var actor = new Actor(new Vector2(0, -15));
        actor.Collider = new Hitbox(8, 11, -4, -11);
        scene.Add(actor);
        scene.Entities.UpdateLists();

        string line;
        while ((line = Console.ReadLine()) != null) {
            string[] move = line.Split(' ');
            bool hitX = actor.MoveH(float.Parse(move[0]), null, null);
            bool hitY = actor.MoveV(float.Parse(move[1]), null, null);
            var r = actor.PositionRemainder;
            Console.WriteLine("actor {0} {1} {2:R} {3:R} {4} {5}",
                actor.X, actor.Y, r.X, r.Y, hitX ? 1 : 0, hitY ? 1 : 0);
        }

        var path = Path.Combine(root, "Content", "Tutorials", "wavedash.bin");
        var frames = PlaybackData.Import(File.ReadAllBytes(path));
        // Only compare the first jump through the apex after the ground dash.
        for (int i = 28; i <= 85; i++) {
            var point = frames[i].Position;
            Console.WriteLine("clip {0} {1} {2}", i, point.X, point.Y);
        }
    }
}
