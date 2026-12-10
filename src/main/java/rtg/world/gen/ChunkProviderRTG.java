package rtg.world.gen;

import java.util.*;

import net.minecraft.block.Block;
import net.minecraft.block.BlockFalling;
import net.minecraft.entity.EnumCreatureType;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S21PacketChunkData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.PlayerManager;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.IProgressUpdate;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.SpawnerAnimals;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.gen.MapGenBase;
import net.minecraft.world.gen.MapGenCaves;
import net.minecraft.world.gen.MapGenRavine;
import net.minecraft.world.gen.feature.WorldGenLiquids;
import net.minecraft.world.gen.structure.MapGenMineshaft;
import net.minecraft.world.gen.structure.MapGenScatteredFeature;
import net.minecraft.world.gen.structure.MapGenStronghold;
import net.minecraft.world.gen.structure.MapGenVillage;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.util.BlockSnapshot;
import net.minecraftforge.event.terraingen.ChunkProviderEvent;
import net.minecraftforge.event.terraingen.DecorateBiomeEvent;
import net.minecraftforge.event.terraingen.PopulateChunkEvent;
import net.minecraftforge.event.terraingen.TerrainGen;
import net.minecraftforge.event.world.ChunkEvent;
import static net.minecraftforge.event.terraingen.InitMapGenEvent.EventType.*;

import cpw.mods.fml.common.eventhandler.Event.Result;
import cpw.mods.fml.common.registry.GameData;

import rtg.api.biome.BiomeConfig;
import rtg.config.rtg.ConfigRTG;
import rtg.util.*;
import rtg.world.WorldTypeRTG;
import rtg.world.biome.BiomeAnalyzer;
import rtg.world.biome.RTGBiomeProvider;
import rtg.world.biome.WorldChunkManagerRTG;
import rtg.world.biome.realistic.RealisticBiomeBase;
import rtg.world.biome.realistic.RealisticBiomePatcher;


public class ChunkProviderRTG implements IChunkProvider
{
    private final MapGenBase caveGenerator;
    private final MapGenBase ravineGenerator;
    private final MapGenStronghold strongholdGenerator;
    private final MapGenMineshaft mineshaftGenerator;
    private final MapGenVillage villageGenerator;
    private final MapGenScatteredFeature scatteredFeatureGenerator;
    private boolean mapFeaturesEnabled;
    private final int worldHeight;
    private final boolean isRTGWorld;
    private final int sampleSize = 8;
    private final int sampleArraySize;
    private BiomeAnalyzer analyzer = new BiomeAnalyzer();
    private int [] xyinverted = analyzer.xyinverted();
    
    private Block bedrockBlock = GameData.getBlockRegistry().getObject(ConfigRTG.bedrockBlockId);
    private byte bedrockByte = (byte)ConfigRTG.bedrockBlockByte;

    private Random rand;
    private Random mapRand;
    private World worldObj;
    protected RTGBiomeProvider cmr;
    private final LandscapeGenerator landscapeGenerator;
    private OpenSimplexNoise simplex;
    private CellNoise cell;
	//private RealisticBiomeBase[] biomesForGeneration;
	private BiomeGenBase[] baseBiomesList;
    private int[] biomeData;
    private float[] testHeight;
    private boolean[] biomesGeneratedInChunk;
    private float[] borderNoise;
    private long worldSeed;
    private RealisticBiomePatcher biomePatcher;
    private HashMap<PlaneLocation,Chunk> inGeneration = new HashMap<PlaneLocation,Chunk>();
    private HashSet<PlaneLocation> toCheck = new HashSet<PlaneLocation>();
    private static String rtgTerrain = "RTG Terrain";
    private static String rtgNoise = "RTG Noise";
    
    private AICWrapper aic;
    private boolean isAICExtendingBiomeIdsLimit;
    private Set<Long> serverLoadingChunks;
    // we have to store this callback because it's a WeakReference in the event manager
    public final Acceptor<ChunkEvent.Load> delayedDecorator = new Acceptor<ChunkEvent.Load>() {

        @Override
        public void accept(ChunkEvent.Load accepted) {
            if (accepted.isCanceled()) return;
            int cx = accepted.getChunk().xPosition;
            int cy = accepted.getChunk().zPosition;
            PlaneLocation location = new PlaneLocation.Invariant(cx, cy);
            if (!toCheck.contains(location)) return;
            toCheck.remove(location);
            for (Direction forPopulation: directions) {
                decorateIfOtherwiseSurrounded(worldObj.getChunkProvider(), location, forPopulation);
            }
            //clearDecorations(0);
        }

    };

    Accessor<ChunkProviderServer,Set<Long>> forServerLoadingChunks = new Accessor<ChunkProviderServer,Set<Long>>("loadingChunks");

    private Compass compass = new Compass();
    ArrayList<Direction> directions = compass.directions();
    private PlaneLocation.Probe probe = new PlaneLocation.Probe(0, 0);
    private final PlaneLocation.Probe existsProbe = new PlaneLocation.Probe(0, 0);

    /** Block and metadata buffers reused across chunks. Nested generation allocates its own. */
    private Block[] scratchBlocks;
    private byte[] scratchMeta;
    private int scratchDepth;

    private final ChunkGenBudget decorationBudget = new ChunkGenBudget();
    private final HashMap<PlaneLocation, Integer> decorateQueuedTick = new HashMap<PlaneLocation, Integer>();
    private int budgetTick = Integer.MIN_VALUE;
    private long tickStartNanos;
    private long tickSpentNanos;
    private int tickDecorations;
    private boolean skipDecorationsThisTick;
    private boolean guaranteedThisTick;
    private boolean forcedThisTick;
    private boolean overrunRecordedThisTick;

    private static final int DISK_CACHE_MASK = 4095;
    private final long[] diskCacheKey = new long[DISK_CACHE_MASK + 1];
    private final byte[] diskCacheVal = new byte[DISK_CACHE_MASK + 1];
    private final int[] diskCacheStamp = new int[DISK_CACHE_MASK + 1];
    private int diskCacheTick = Integer.MIN_VALUE;
    private int diskCacheGen = 1;

    private final WorldGenLiquids flowingWaterGen = new WorldGenLiquids(Blocks.flowing_water);
    private final WorldGenLiquids flowingLavaGen = new WorldGenLiquids(Blocks.flowing_lava);

    public ChunkProviderRTG(World world, long l) {

        worldObj = world;
        cmr = (WorldChunkManagerRTG) worldObj.getWorldChunkManager();
        worldHeight = worldObj.provider.getActualHeight();

        rand = new Random(l);
        simplex = new OpenSimplexNoise(l);
        cell = new SimplexCellularNoise(l);

        landscapeGenerator = new LandscapeGenerator(simplex,cell);

    	mapRand = new Random(l);
    	worldSeed = l;

        Map<String, String> m = new HashMap<>();
        m.put("size", "0");
        m.put("distance", "24");

        mapFeaturesEnabled = world.getWorldInfo().isMapFeaturesEnabled();
        isRTGWorld = world.getWorldInfo().getTerrainType() instanceof WorldTypeRTG;

        if (isRTGWorld && ConfigRTG.enableCaveModifications) {
            caveGenerator = TerrainGen.getModdedMapGen(new MapGenCavesRTG(), CAVE);
        }
        else {
            caveGenerator = TerrainGen.getModdedMapGen(new MapGenCaves(), CAVE);
        }
        
        if (isRTGWorld && ConfigRTG.enableRavineModifications) {
            ravineGenerator = TerrainGen.getModdedMapGen(new MapGenRavineRTG(), RAVINE);
        }
        else {
            ravineGenerator = TerrainGen.getModdedMapGen(new MapGenRavine(), RAVINE);
        }

        villageGenerator = (MapGenVillage) TerrainGen.getModdedMapGen(new MapGenVillage(m), VILLAGE);
		strongholdGenerator = (MapGenStronghold) TerrainGen.getModdedMapGen(new MapGenStronghold(), STRONGHOLD);
		mineshaftGenerator = (MapGenMineshaft) TerrainGen.getModdedMapGen(new MapGenMineshaft(), MINESHAFT);
		scatteredFeatureGenerator = (MapGenScatteredFeature) TerrainGen.getModdedMapGen(new MapGenScatteredFeature(), SCATTERED_FEATURE);

		CanyonColour.init(l);

        sampleArraySize = sampleSize * 2 + 5;

        baseBiomesList = new BiomeGenBase[256];
        biomeData = new int[sampleArraySize * sampleArraySize];
    	testHeight = new float[256];
    	biomesGeneratedInChunk = new boolean[256];
    	borderNoise = new float[256];
    	biomePatcher = new RealisticBiomePatcher();
    	
    	aic = new AICWrapper();
    	isAICExtendingBiomeIdsLimit = aic.isAICExtendingBiomeIdsLimit();

        // set up the cache of available chunks
        availableChunks = new LimitedMap<PlaneLocation,Chunk>(1000);

        // check for bogus world
        if (worldObj == null) throw new RuntimeException("Attempt to create chunk provider without a world");
    }

    public void isFakeGenerator() {
        this.mapFeaturesEnabled = false;
    }

    //private HashSet<PlaneLocation> everGenerated = new HashSet<PlaneLocation>();
    private TimedHashSet<PlaneLocation> chunkMade  = new TimedHashSet<PlaneLocation>(5*1000);
    private final LimitedMap<PlaneLocation,Chunk> availableChunks;

    @Override
    public Chunk provideChunk(final int cx, final int cy)
    {
        final PlaneLocation chunkLocation = new PlaneLocation.Invariant(cx,cy);
        if (inGeneration.containsKey(chunkLocation)) {
            return inGeneration.get(chunkLocation);
        }
        //if (availableChunks.size() > 1000) throw new RuntimeException();
        if (chunkMade.contains(chunkLocation)) {
            Chunk available;
            available = availableChunks.get(chunkLocation);
            // this should never be happening but it came up when Forge/MC re-requested an already
            // made chunk for a lighting check (???)

            // we are having a problem with Forge complaining about double entity registration
            // so we'll unload any loaded entities
            if (available != null) {
                List [] entityLists = available.entityLists;
                for (int i = 0; i< entityLists.length; i++) {
                    Iterator iterator = entityLists[i].iterator();
                    while (iterator.hasNext()) {

                        iterator.next();
                        iterator.remove();
                    }
                    worldObj.unloadEntities(entityLists[i]);
                }
                toCheck.add(chunkLocation);
                return available;
            }
        }

        //if (everGenerated.contains(chunkLocation)) throw new RuntimeException();
        
        TimeTracker.manager.start(rtgTerrain);
    	rand.setSeed((long)cx * 0x4f9939f508L + (long)cy * 0x1ef1565bd5L);
        scratchDepth++;
        try {
        Block[] blocks = scratchDepth == 1 ? reusedBlocks() : new Block[65536];
        byte[] metadata = scratchDepth == 1 ? reusedMeta() : new byte[65536];
        int k;

        ChunkLandscape landscape = landscapeGenerator.landscape(cmr, cx *16, cy*16);

        generateTerrain(cmr, cx, cy, blocks, metadata, landscape.biome, landscape.noise);
        // that routine can change the blocks.
        //get standard biome Data

        for (int ci = 0; ci < 256; ci++) {
            biomesGeneratedInChunk[landscape.biome[ci].baseBiome.biomeID] = true;
        }

        for(k = 0; k < 256; k++)
        {
            if(biomesGeneratedInChunk[k] )
            {
                RealisticBiomeBase.getBiome(k).generateMapGen(blocks, metadata, worldSeed, worldObj, cmr, mapRand, cx, cy, simplex, cell, landscape.noise);
                biomesGeneratedInChunk[k] = false;
            }
            try {
                baseBiomesList[k] = landscape.biome[k].baseBiome;
            } catch (Exception e) {
                baseBiomesList[k] = biomePatcher.getPatchedBaseBiome(""+landscape.biome[k].baseBiome.biomeID);
            }
        }

        replaceBlocksForBiome(cx, cy, blocks, metadata, landscape.biome, baseBiomesList, landscape.noise, landscape.river);

        caveGenerator.func_151539_a(this, worldObj, cx, cy, blocks);
        ravineGenerator.func_151539_a(this, worldObj, cx, cy, blocks);

        if (mapFeaturesEnabled) {

            if (ConfigRTG.generateMineshafts) {
                try {
                    mineshaftGenerator.func_151539_a(this, this.worldObj, cx, cy, blocks);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }

            if (ConfigRTG.generateStrongholds) {
                try {
                    strongholdGenerator.func_151539_a(this, this.worldObj, cx, cy, blocks);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }

            if (ConfigRTG.generateVillages) {
                try {
                    villageGenerator.func_151539_a(this, this.worldObj, cx, cy, blocks);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }

            if (ConfigRTG.generateScatteredFeatures) {
                try {
                    scatteredFeatureGenerator.func_151539_a(this, this.worldObj, cx, cy, blocks);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }
        }

        // store in the in process pile
        Chunk chunk = new Chunk(this.worldObj, blocks, metadata, cx, cy);
        inGeneration.put(chunkLocation, chunk);
        
        if(isAICExtendingBiomeIdsLimit){
        	aic.setBiomeArray(chunk, baseBiomesList, xyinverted);
        } else {
        	// doJitter no longer needed as the biome array gets fixed
        	byte[] abyte1 = chunk.getBiomeArray();
        	for (k = 0; k < abyte1.length; ++k)
        	{
        		// biomes are y-first and terrain x-first
        		/*
        		* This 2 line separation is needed, because otherwise, AIC's dynamic patching algorith detects vanilla pattern here and patches this part following vanilla logic.
        		* Which causes game to crash.
        		* I cannot do much on my part, so i have to do it here.
        		* - Elix_x
        		*/
        		byte b = (byte)this.baseBiomesList[this.xyinverted[k]].biomeID;
        		abyte1[k] = b;
        	}
        	chunk.setBiomeArray(abyte1);
        }
        chunk.generateSkylightMap();
        toCheck.add(chunkLocation);

        // remove from in process pile
        inGeneration.remove(chunkLocation);
        this.chunkMade.add(chunkLocation);
        //this.everGenerated.add(chunkLocation);
        /*if (!chunkMade.contains(chunkLocation)||!everGenerated.contains(chunkLocation)) {
            throw new RuntimeException(chunkLocation.toString() +  chunkMade.size());
        }*/
        availableChunks.put(chunkLocation,chunk);
        TimeTracker.manager.stop(rtgTerrain);
        return chunk;
        } finally {
            scratchDepth--;
        }
    }

    private Block[] reusedBlocks() {
        if (scratchBlocks == null) scratchBlocks = new Block[65536];
        return scratchBlocks;
    }

    private byte[] reusedMeta() {
        if (scratchMeta == null) scratchMeta = new byte[65536];
        else Arrays.fill(scratchMeta, (byte) 0);
        return scratchMeta;
    }

    public void decorateIfOtherwiseSurrounded(IChunkProvider world, PlaneLocation source, Direction fromNewChunk) {

        // check if this is the master provider
        if (WorldTypeRTG.chunkProvider != this) return;

        // see if otherwise surrounded besides the new chunk
        int cx = source.x() + fromNewChunk.xOffset;
        int cy = source.z() + fromNewChunk.zOffset;
        
        // check to see if already decorated; shouldn't be but just in case
        probe.setX(cx);
        probe.setZ(cy);
        if (this.alreadyDecorated.contains(probe)) return;
        // if an in-process chunk; we'll get a populate call later;
        // if (this.inGeneration.containsKey(probe)) return;

        for (Direction checked: directions) {
            if (checked == compass.opposite(fromNewChunk)) continue; // that's the new chunk
            if (!chunkExists(world,cx+checked.xOffset, cy+checked.zOffset)) return;// that one's missing
        }
        // passed all checks
        addToDecorationList(new PlaneLocation.Invariant(cx,cy));
        //this.doPopulate(world, cx, cy);
    }

    public void generateTerrain(RTGBiomeProvider cmr, int cx, int cy, Block[] blocks, byte[] metadata, RealisticBiomeBase biomes[], float[] noise) {

    	int p, h;
    	for(int i = 0; i < 16; i++)
    	{
    		for(int j = 0; j < 16; j++)
    		{
    			h = (int)noise[j * 16 + i];

    			for(int k = 0; k < 256; k++)
    			{
    				p = (j * 16 + i) * 256 + k;
    				if(k > h)
    				{
    					if(k < 63)
        				{
        					blocks[p] = Blocks.water;
        				}
        				else
        				{
        					blocks[p] = Blocks.air;
        				}
    				}
    				else
    				{
    					blocks[p] = Blocks.stone;
    				}
    			}
    		}
    	}
    }

    private static final int centerLocationIndex = 312;// this is x=8, y=8 with the calcs below

    private boolean totalNotOne(float [] tested) {
        float total = 0;
        for (int i = 0; i < tested.length; i++) {
            total += tested[i];
        }
        if (total<.999||total>1.001f) return true;
        return false;
    }

    public String description(float [] biomeArray) {
        String result = "";
        for (int i = 0 ; i < BiomeGenBase.getBiomeGenArray().length; i ++) {
            if (biomeArray[i]>0) {
                result += " " + i + " " + biomeArray[i];
            }
        }
        return result;
    }

    public static String firstBlock;
    public static String biomeLayoutActivity = "Biome Layout";

    public void replaceBlocksForBiome(int cx, int cy, Block[] blocks, byte[] metadata, RealisticBiomeBase[] biomes, BiomeGenBase[] base, float[] n) {
        replaceBlocksForBiome(cx, cy, blocks, metadata, biomes, base, n, null);
    }

    public void replaceBlocksForBiome(int cx, int cy, Block[] blocks, byte[] metadata, RealisticBiomeBase[] biomes, BiomeGenBase[] base, float[] n, float[] riverMap) {

        ChunkProviderEvent.ReplaceBiomeBlocks event = new ChunkProviderEvent.ReplaceBiomeBlocks(this, cx, cy, blocks, metadata, base, worldObj);
        MinecraftForge.EVENT_BUS.post(event);
        if (event.getResult() == Result.DENY) return;

    	int i, j, depth;
    	float river;
    	for(i = 0; i < 16; i++)
    	{
    		for(j = 0; j < 16; j++)
    		{
    			RealisticBiomeBase biome = biomes[j * 16 + i];

    			// landscape.river is already -getRiverStrength for this column
    			river = riverMap != null ? riverMap[j * 16 + i] : -cmr.getRiverStrength(cx * 16 + j, cy * 16 + i);
    			depth = -1;

    			biome.rReplace(blocks, metadata, cx * 16 + j, cy * 16 + i, i, j, depth, worldObj, rand, simplex, cell, n, river, base);

    			int rough;
    			int flatBedrockLayers = (int) ConfigRTG.flatBedrockLayers;
    			flatBedrockLayers = flatBedrockLayers < 0 ? 0 : (flatBedrockLayers > 5 ? 5 : flatBedrockLayers);
    			    			
    			if (flatBedrockLayers > 0) {
    			    for (int bl = 0; bl < flatBedrockLayers; bl++) {
    			        blocks[(j * 16 + i) * 256 + bl] = bedrockBlock;
    			        metadata[(j * 16 + i) * 256 + bl] = bedrockByte;
    			    }
    			}
    			else {
    			    
    			    blocks[(j * 16 + i) * 256] = bedrockBlock;
    			    metadata[(j * 16 + i) * 256] = bedrockByte;
                    
                    rough = rand.nextInt(2);
                    blocks[(j * 16 + i) * 256 + rough] = bedrockBlock;
                    metadata[(j * 16 + i) * 256 + rough] = bedrockByte;
                    
                    rough = rand.nextInt(3);
                    blocks[(j * 16 + i) * 256 + rough] = bedrockBlock;
                    metadata[(j * 16 + i) * 256 + rough] = bedrockByte;
                    
                    rough = rand.nextInt(4);
                    blocks[(j * 16 + i) * 256 + rough] = bedrockBlock;
                    metadata[(j * 16 + i) * 256 + rough] = bedrockByte;
                    
                    rough = rand.nextInt(5);
                    blocks[(j * 16 + i) * 256 + rough] = bedrockBlock;
                    metadata[(j * 16 + i) * 256 + rough] = bedrockByte;
    			}

    		}
    	}
    }

    @Override
	public Chunk loadChunk(int par1, int par2) {
        //if (1>0) throw new RuntimeException();
        return provideChunk(par1, par2);
    }

    private double[] func_4061_a(double ad[], int i, int j, int k, int l, int i1, int j1)
    {
    	return null;
    }

    private boolean generationKnown(int par1, int par2) {
        existsProbe.setX(par1);
        existsProbe.setZ(par2);
        return inGeneration.containsKey(existsProbe)
            || toCheck.contains(existsProbe)
            || this.chunkMade.contains(existsProbe);
    }

    private boolean chunkExists(IChunkProvider world, int par1, int par2) {
        if (generationKnown(par1, par2)) return true;
        if  (world.chunkExists(par1, par2)) return true;
        return chunkOnDisk(par1, par2);
    }

    @Override
    public boolean chunkExists(int par1, int par2) {
        return generationKnown(par1, par2) || chunkOnDisk(par1, par2);
    }

    /** Same-tick cache around region-file existence checks. A miss opens a region file and can stall the tick. */
    private boolean chunkOnDisk(int par1, int par2) {
        int tick = currentTick();
        if (tick != diskCacheTick) {
            diskCacheTick = tick;
            diskCacheGen++;
            if (diskCacheGen == 0) {
                Arrays.fill(diskCacheStamp, 0);
                diskCacheGen = 1;
            }
        }
        long key = rtg.util.LongTimedCache.pack(par1, par2);
        int slot = (int) (key ^ (key >>> 32));
        slot = (slot & 0x7FFFFFFF) & DISK_CACHE_MASK;
        for (int n = 0; n < 8; n++) {
            int i = (slot + n) & DISK_CACHE_MASK;
            if (diskCacheStamp[i] != diskCacheGen) {
                boolean exists = chunkLoader().chunkExists(worldObj, par1, par2);
                diskCacheStamp[i] = diskCacheGen;
                diskCacheKey[i] = key;
                diskCacheVal[i] = exists ? (byte) 1 : (byte) 2;
                return exists;
            }
            if (diskCacheKey[i] == key) return diskCacheVal[i] == 1;
        }
        return chunkLoader().chunkExists(worldObj, par1, par2);
    }

    private static int currentTick() {
        MinecraftServer server = MinecraftServer.getServer();
        return server == null ? 0 : server.getTickCounter();
    }

    @Override
    public void populate(IChunkProvider ichunkprovider, int chunkX, int chunkZ){
        // check if this is the master provider
        if (WorldTypeRTG.chunkProvider != this) return;
        // Do not force isLightPopulated here. ArchaicFix Phosphor leaves it false until
        // neighbour chunks are light-initialized, then finishes overhang skylight on the
        // next tickChunk retry. Forcing it true skipped that pass and left pitch-black gaps.
        //if (this.alreadyDecorated.contains(new PlaneLocation.Invariant(chunkX, chunkZ))) return;
        if (this.neighborsDone(ichunkprovider, chunkX, chunkZ)) {
            this.doPopulate(ichunkprovider, chunkX, chunkZ);
        }
        // The chunk vanilla asked for is done. Anything else waits for this tick's budget
        // so a cascade of surrounded neighbours cannot freeze the game.
        if (ConfigRTG.throttleChunkDecoration) drainDecorations(false);
        else clearDecorations(0);
    }
    
    public Runnable clearOnServerClose() {
        return new Runnable () {
            public void run() {
                clearToDecorateList();
            }
        };
    }

    private void clearToDecorateList() {
        if (WorldTypeRTG.chunkProvider != this) return;
        if (populating) return;// in process, do later;
        // we have to make a copy of the set to work on or we'll get errors
        IChunkProvider ichunkprovider = worldObj.getChunkProvider();
        Set<PlaneLocation> toProcess = doableLocations(0);
        while (toProcess.size() >0) {
            for (PlaneLocation location: toProcess) {
                removeFromDecorationList(location);
            }
            for (PlaneLocation location: toProcess) {
                doPopulate(ichunkprovider,location.x(),location.z());
            }
            // and loop because the decorating might have created other chunks to decorate;
            toProcess = doableLocations(0);
        }
        flushChunkResends();
    }

    private void clearDecorations(int limit) {
        if (WorldTypeRTG.chunkProvider != this) return;
        IChunkProvider ichunkprovider = worldObj.getChunkProvider();
        Set<PlaneLocation> toProcess = doableLocations(limit);
        for (PlaneLocation location: toProcess) {
                removeFromDecorationList(location);
            }
        for (PlaneLocation location: toProcess) {
            doPopulate(ichunkprovider,location.x(),location.z());
        }
    }

    private Set<PlaneLocation> doableLocations(int limit) {
        HashSet<PlaneLocation> toProcess = new HashSet<PlaneLocation>();
        int found = 0;
        synchronized(toDecorate) {
            for (PlaneLocation location: toDecorate) {
                Chunk existing;
                existing = availableChunks.get(location);
                if (existing != null) {
                    if (!existing.isTerrainPopulated) {
                        //continue; // not populated so let more "normal" systems handle it
                    }
                }
                if (inGeneration.containsKey(location)) continue;
                toProcess.add(location);
                if (++found == limit) return toProcess;
            }
        }
        return toProcess;
    }

    private Converter<Chunk,PlaneLocation> keyer() {
        return new Converter<Chunk,PlaneLocation>() {

            @Override
            public final PlaneLocation result(Chunk original) {
                return new PlaneLocation.Invariant(original.xPosition, original.zPosition);
            }

        };
    }
    private boolean populating = false;
    private static ChunkProviderRTG populatingProvider;

    private final HashSet<PlaneLocation> toDecorate = new HashSet<PlaneLocation>();
    /** Chunks whose decoration should go out as one S21, not a per-block update. */
    private final HashSet<Long> pendingChunkResends = new HashSet<Long>();
    private LimitedSet<PlaneLocation> alreadyDecorated  = new LimitedSet<PlaneLocation>(1000);
    //private HashSet<PlaneLocation> everDecorated  = new HashSet<PlaneLocation>();

    private final void addToDecorationList(PlaneLocation toAdd) {
        synchronized(toDecorate) {
            if (toDecorate.add(toAdd)) {
                decorateQueuedTick.put(toAdd, Integer.valueOf(currentTick()));
            }
        }
    }

    private final void removeFromDecorationList(PlaneLocation toAdd) {
        synchronized(toDecorate) {
            if (toDecorate.remove(toAdd)) {
                decorateQueuedTick.remove(toAdd);
            }
        }
    }

    /** Called at the start of each server tick. Opens a fresh decoration budget. */
    public void onServerTickStart() {
        budgetTick = currentTick();
        tickStartNanos = System.nanoTime();
        tickSpentNanos = 0L;
        tickDecorations = 0;
        guaranteedThisTick = false;
        forcedThisTick = false;
        overrunRecordedThisTick = false;
        if (ConfigRTG.amortizeChunkGenOverruns && decorationBudget.hasDebt()) {
            decorationBudget.payDown(decorationWindowNanos());
            skipDecorationsThisTick = true;
        } else {
            skipDecorationsThisTick = false;
        }
    }

    /** End-of-tick drain. Records an overrun once, after every populate call has shared the budget. */
    public void finishDecorationTick() {
        drainDecorations(true);
        if (!populating) flushChunkResends();
    }

    private void drainDecorations(boolean recordOverrun) {
        if (WorldTypeRTG.chunkProvider != this) return;
        // FastCraft refuses re-entrant decoration. RTG queues it instead, so a nested populate
        // must not start another drain while this one is still inside doPopulate.
        if (populating) return;
        if (!ConfigRTG.throttleChunkDecoration) {
            clearDecorations(0);
            return;
        }
        if (currentTick() != budgetTick) onServerTickStart();
        if (skipDecorationsThisTick) {
            forceAgedDecoration();
            return;
        }

        int max = ConfigRTG.maxChunkDecorationsPerTick;
        if (max < 1) max = 1;
        IChunkProvider ichunkprovider = worldObj.getChunkProvider();
        while (tickDecorations < max) {
            if (guaranteedThisTick && !withinDecorationBudget()) break;
            Set<PlaneLocation> next = doableLocations(1);
            if (next.isEmpty()) break;
            PlaneLocation location = next.iterator().next();
            removeFromDecorationList(location);
            long before = System.nanoTime();
            doPopulate(ichunkprovider, location.x(), location.z());
            long took = System.nanoTime() - before;
            tickSpentNanos += took;
            decorationBudget.recordPopulate(took);
            tickDecorations++;
            guaranteedThisTick = true;
        }
        if (recordOverrun && !overrunRecordedThisTick && ConfigRTG.amortizeChunkGenOverruns && ConfigRTG.chunkGenBudgetMs > 0) {
            decorationBudget.recordOverrun(decorationWindowNanos(), tickSpentNanos);
            overrunRecordedThisTick = true;
        }
        forceAgedDecoration();
    }

    private boolean withinDecorationBudget() {
        if (ConfigRTG.chunkGenBudgetMs <= 0) return true;
        long elapsed = System.nanoTime() - tickStartNanos;
        long cap = decorationWindowNanos();
        long tickLeft = 50_000_000L - elapsed;
        if (tickLeft < cap) cap = tickLeft;
        if (cap < 0L) cap = 0L;
        long remaining = cap - tickSpentNanos;
        return remaining > 0L && decorationBudget.canAffordPopulate(remaining);
    }

    private long decorationWindowNanos() {
        int ms = ConfigRTG.chunkGenBudgetMs;
        if (ms <= 0) return 50_000_000L;
        return (long) ms * 1_000_000L;
    }

    /** One overdue chunk per tick, even when the budget is already spent. */
    private void forceAgedDecoration() {
        if (forcedThisTick) return;
        int threshold = ConfigRTG.forceDecorateAgeTicks;
        if (threshold <= 0) return;
        int now = currentTick();
        PlaneLocation oldest = null;
        int oldestQueued = Integer.MAX_VALUE;
        synchronized (toDecorate) {
            for (PlaneLocation location : toDecorate) {
                Integer queued = decorateQueuedTick.get(location);
                int q = queued == null ? now : queued.intValue();
                if (now - q < threshold) continue;
                if (oldest == null || q < oldestQueued) {
                    oldest = location;
                    oldestQueued = q;
                }
            }
        }
        if (oldest == null) return;
        if (inGeneration.containsKey(oldest)) return;
        forcedThisTick = true;
        removeFromDecorationList(oldest);
        long before = System.nanoTime();
        doPopulate(worldObj.getChunkProvider(), oldest.x(), oldest.z());
        decorationBudget.recordPopulate(System.nanoTime() - before);
    }

    private void doPopulate(IChunkProvider ichunkprovider, int chunkX, int chunkZ) {

        // don't populate if already done

        PlaneLocation location = new PlaneLocation.Invariant(chunkX, chunkZ);
        //Logger.warn("trying to decorate "+location.toString());
        if (alreadyDecorated.contains(location)) return;

        if (populating) {
            // this has been created by another decoration; put in todo pile
            addToDecorationList(location);
            return;
        }

        if (populatingProvider != null) {
            throw new RuntimeException(toString() + " " + populatingProvider.toString());
        }
        if (inGeneration.containsKey(location)) {
            addToDecorationList(location);
            return;
        }
        //Logger.warn("decorating");
        alreadyDecorated.add(location);
        populating = true;
        populatingProvider = this;
        boolean restoreCapture = worldObj.captureBlockSnapshots;
        int capturedAt = worldObj.capturedBlockSnapshots.size();
        // Hold client packets for the whole decoration. Each setBlock otherwise becomes
        // a multiblock entry, and the client relights and remeshes every one of them.
        worldObj.captureBlockSnapshots = true;
        try {

        TimeTracker.manager.start("RTG populate");
        TimeTracker.manager.start("Features");
        BlockFalling.fallInstantly = true;

		int worldX = chunkX * 16;
        int worldZ = chunkZ * 16;
        TimeTracker.manager.start(biomeLayoutActivity);
        RealisticBiomeBase biome = cmr.getBiomeDataAt(worldX + 16, worldZ + 16);
        TimeTracker.manager.stop(biomeLayoutActivity);
        this.rand.setSeed(this.worldObj.getSeed());
        long i1 = this.rand.nextLong() / 2L * 2L + 1L;
        long j1 = this.rand.nextLong() / 2L * 2L + 1L;
        this.rand.setSeed((long)chunkX * i1 + (long)chunkZ * j1 ^ this.worldObj.getSeed());
        boolean hasPlacedVillageBlocks = false;
        boolean gen = false;

        MinecraftForge.EVENT_BUS.post(new PopulateChunkEvent.Pre(ichunkprovider, worldObj, rand, chunkX, chunkZ, hasPlacedVillageBlocks));

        if (mapFeaturesEnabled) {

            TimeTracker.manager.start("Mineshafts");
            if (ConfigRTG.generateMineshafts) {
                try {
                    mineshaftGenerator.generateStructuresInChunk(worldObj, rand, chunkX, chunkZ);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }
            TimeTracker.manager.stop("Mineshafts");

            TimeTracker.manager.start("Strongholds");
            if (ConfigRTG.generateStrongholds) {
                try {
                    strongholdGenerator.generateStructuresInChunk(worldObj, rand, chunkX, chunkZ);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }
            TimeTracker.manager.stop("Strongholds");

            TimeTracker.manager.start("Villages");
            if (ConfigRTG.generateVillages) {
                try {
                    hasPlacedVillageBlocks = villageGenerator.generateStructuresInChunk(worldObj, rand, chunkX, chunkZ);
                }
                catch (Exception e) {

                    hasPlacedVillageBlocks = false;

                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }
            TimeTracker.manager.stop("Villages");

            TimeTracker.manager.start("Scattered");
            if (ConfigRTG.generateScatteredFeatures) {
                try {
                    scatteredFeatureGenerator.generateStructuresInChunk(worldObj, rand, chunkX, chunkZ);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }
            TimeTracker.manager.stop("Scattered");
        }

        TimeTracker.manager.start("Pools");
        biome.rPopulatePreDecorate(ichunkprovider, worldObj, rand, chunkX, chunkZ, hasPlacedVillageBlocks);
        TimeTracker.manager.stop("Pools");

        /**
         * What is this doing? And why does it need to be done here? - Pink
         * Answer: building a frequency table of nearby biomes - Zeno. 
         */

        final int adjust = 24;// seems off? but decorations aren't matching their chunks.

        TimeTracker.manager.start(biomeLayoutActivity);
        for (int bx = -4; bx <= 4; bx++) {
            
        	for(int by = -4; by <= 4; by++)
        	{
        		borderNoise[landscapeGenerator.getBiomeDataAt(cmr,worldX + adjust + bx * 4, worldZ + adjust  + by * 4)] += 0.01234569f;
        	}
        }
        TimeTracker.manager.stop(biomeLayoutActivity);
        TimeTracker.manager.stop("Features");
        /**
         * ########################################################################
         * # START DECORATE BIOME
         * ########################################################################
         */

        TimeTracker.manager.start("Decorations");
        MinecraftForge.EVENT_BUS.post(new DecorateBiomeEvent.Pre(worldObj, rand, worldX, worldZ));

        //Initialise variables.
        float river = -cmr.getRiverStrength(worldX + 16, worldZ + 16);
        
        //Clay.
        biome.rDecorateClay(worldObj, rand, chunkX, chunkZ, river, worldX, worldZ);
        
        //Border noise. (Does this have to be done here? - Pink)
        RealisticBiomeBase realisticBiome;
        float snow = 0f;
        
        for(int bn = 0; bn < 256; bn++)
        {
        	if(borderNoise[bn] > 0f)
        	{
        		if(borderNoise[bn] >= 1f)
        		{
        			borderNoise[bn] = 1f;
        		}

                realisticBiome = RealisticBiomeBase.getBiome(bn);
                
                // Do we need to patch the biome?
                if (realisticBiome == null)
                {
                    realisticBiome = biomePatcher.getPatchedRealisticBiome("NULL biome (" + bn + ") found when generating border noise.");
                }
                
                /**
                 * When decorating the biome, we need to look at the biome configs to see if RTG is allowed to decorate it.
                 * If the biome configs don't allow it, then we try to let the base biome decorate itself.
                 * However, there are some mod biomes that crash when they try to decorate themselves,
                 * so that's what the try/catch is for. If it fails, then it falls back to RTG decoration.
                 */
                if (ConfigRTG.enableRTGBiomeDecorations && realisticBiome.config._boolean(BiomeConfig.useRTGDecorationsId)) {

                	realisticBiome.decorateInAnOrderlyFashion(this.worldObj, this.rand, worldX, worldZ, simplex, cell, borderNoise[bn], river, hasPlacedVillageBlocks);
                }
                else {
                    
                    try {
                        
                        realisticBiome.baseBiome.decorate(this.worldObj, rand, worldX, worldZ);
                    }
                    catch (Exception e) {

                    	realisticBiome.decorateInAnOrderlyFashion(this.worldObj, this.rand, worldX, worldZ, simplex, cell, borderNoise[bn], river, hasPlacedVillageBlocks);
                    }
                }

                if(realisticBiome.baseBiome.temperature < 0.15f)
                {
                	snow -= 0.6f * borderNoise[bn];
                }
                else
                {
                	snow += 0.6f * borderNoise[bn];
                }
                borderNoise[bn] = 0f;
        	}
        }
        
        MinecraftForge.EVENT_BUS.post(new DecorateBiomeEvent.Post(worldObj, rand, worldX, worldZ));

        TimeTracker.manager.stop("Decorations");
        /**
         * ########################################################################
         * # END DECORATE BIOME
         * ########################################################################
         */
        TimeTracker.manager.start("Post-decorations");
        biome.rPopulatePostDecorate(ichunkprovider, worldObj, rand, chunkX, chunkZ, hasPlacedVillageBlocks);
        
        //Flowing water.
        if (ConfigRTG.flowingWaterChance > 0) {
	        if (rand.nextInt(ConfigRTG.flowingWaterChance) == 0) {
	    		for(int l18 = 0; l18 < 50; l18++)
	    		{
	    			int l21 = worldX + rand.nextInt(16);// + 8;
	    			int k23 = rand.nextInt(rand.nextInt(worldHeight - 16) + 10);
	    			int l24 = worldZ + rand.nextInt(16);// + 8;
	    			flowingWaterGen.generate(worldObj, rand, l21, k23, l24);
	    		}
	        }
        }

        //Flowing lava.
        if (ConfigRTG.flowingLavaChance > 0) {
	        if (rand.nextInt(ConfigRTG.flowingLavaChance) == 0) {
	    		for(int i19 = 0; i19 < 20; i19++)
	    		{
	    			int i22 = worldX + rand.nextInt(16);// + 8;
	    			int l23 = rand.nextInt(worldHeight / 2);
	    			int i25 = worldZ + rand.nextInt(16);// + 8;
	    			flowingLavaGen.generate(worldObj, rand, i22, l23, i25);
	    		}
	        }
        }

        TimeTracker.manager.stop("Post-decorations");
        TimeTracker.manager.start("Entities");
        probe.setX(chunkX);
        probe.setZ(chunkZ);
        //if (everDecorated.contains(probe)) throw new RuntimeException();
        if (TerrainGen.populate(this, worldObj, rand, chunkX, chunkZ, hasPlacedVillageBlocks, PopulateChunkEvent.Populate.EventType.ANIMALS))
        {
            SpawnerAnimals.performWorldGenSpawning(this.worldObj, worldObj.getBiomeGenForCoords(worldX + 16, worldZ + 16), worldX, worldZ, 16, 16, this.rand);
        }

        TimeTracker.manager.stop("Entities");
        TimeTracker.manager.start("Ice");
        //everDecorated.add(location);
        probe.setX(chunkX);
        probe.setZ(chunkZ);
        //if (!everDecorated.contains(probe)) throw new RuntimeException();
        if (TerrainGen.populate(this, worldObj, rand, chunkX, chunkZ, hasPlacedVillageBlocks, PopulateChunkEvent.Populate.EventType.ICE)) {

            int k1, l1, i2;
            
            for(k1 = 0; k1 < 16; ++k1) {
                
                for(l1 = 0; l1 < 16; ++l1) {
                    
                    i2 = this.worldObj.getPrecipitationHeight(worldX + k1, worldZ + l1);

                    if(this.worldObj.isBlockFreezable(k1 + worldX, i2 - 1, l1 + worldZ)) {
                        this.worldObj.setBlock(k1 + worldX, i2 - 1, l1 + worldZ, Blocks.ice, 0, 2);
                    }

                    if (ConfigRTG.enableSnowLayers && this.worldObj.func_147478_e(k1 + worldX, i2, l1 + worldZ, true)) {
                        this.worldObj.setBlock(k1 + worldX, i2, l1 + worldZ, Blocks.snow_layer, 0, 2);
                    }
                }
            }
        }
        TimeTracker.manager.stop("Ice");

        MinecraftForge.EVENT_BUS.post(new PopulateChunkEvent.Post(ichunkprovider, worldObj, rand, chunkX, chunkZ, hasPlacedVillageBlocks));

        BlockFalling.fallInstantly = false;
        TimeTracker.manager.stop("RTG populate");
        } finally {
            // Trees place blocks past the chunk edge. markBlockForUpdate turns those into
            // S22 packets, and the client relights every one of them on the render thread.
            // Queue the chunk instead and send one S21 after the tick's decoration is done.
            // Leave isLightPopulated alone so Phosphor can still complete neighbour lighting.
            queueChunkResend(chunkX, chunkZ);
            queueCrossChunkResends(chunkX, chunkZ, capturedAt);
            if (worldObj.capturedBlockSnapshots.size() > capturedAt) {
                worldObj.capturedBlockSnapshots.subList(capturedAt, worldObj.capturedBlockSnapshots.size()).clear();
            }
            worldObj.captureBlockSnapshots = restoreCapture;
            populating = false;
            populatingProvider = null;
            BlockFalling.fallInstantly = false;
        }
    }

    private void queueChunkResend(int chunkX, int chunkZ) {
        pendingChunkResends.add(Long.valueOf(LongTimedCache.pack(chunkX, chunkZ)));
    }

    private void queueCrossChunkResends(int chunkX, int chunkZ, int capturedAt) {
        List snapshots = worldObj.capturedBlockSnapshots;
        int size = snapshots.size();
        for (int i = capturedAt; i < size; i++) {
            BlockSnapshot snap = (BlockSnapshot) snapshots.get(i);
            int cx = snap.x >> 4;
            int cz = snap.z >> 4;
            if (cx == chunkX && cz == chunkZ) continue;
            if ((snap.flag & 2) == 0) continue;
            queueChunkResend(cx, cz);
        }
    }

    private void flushChunkResends() {
        if (pendingChunkResends.isEmpty()) return;
        int count = pendingChunkResends.size();
        long[] keys = new long[count];
        int n = 0;
        Iterator packed = pendingChunkResends.iterator();
        while (packed.hasNext()) {
            keys[n++] = ((Long) packed.next()).longValue();
        }
        pendingChunkResends.clear();
        for (int i = 0; i < n; i++) {
            resendDecoratedChunk((int) keys[i], (int) (keys[i] >>> 32));
        }
    }

    /** One chunk packet instead of the per-block updates decoration would have sent. */
    private void resendDecoratedChunk(int chunkX, int chunkZ) {
        if (!(this.worldObj instanceof WorldServer)) return;
        WorldServer server = (WorldServer) this.worldObj;
        PlayerManager manager = server.getPlayerManager();
        if (manager == null) return;
        Chunk chunk = server.getChunkFromChunkCoords(chunkX, chunkZ);
        S21PacketChunkData blocks = new S21PacketChunkData(chunk, false, 65535);
        List players = server.playerEntities;
        for (int i = 0; i < players.size(); i++) {
            Object player = players.get(i);
            if (!(player instanceof EntityPlayerMP)) continue;
            EntityPlayerMP mp = (EntityPlayerMP) player;
            if (!manager.isPlayerWatchingChunk(mp, chunkX, chunkZ)) continue;
            mp.playerNetServerHandler.sendPacket(blocks);
            Iterator tiles = chunk.chunkTileEntityMap.values().iterator();
            while (tiles.hasNext()) {
                TileEntity tile = (TileEntity) tiles.next();
                Packet description = tile.getDescriptionPacket();
                if (description != null) mp.playerNetServerHandler.sendPacket(description);
            }
        }
    }

    public boolean neighborsDone(IChunkProvider world, int cx, int cz) {
        if (!chunkExists(world,cx - 1, cz - 1)) return false;
        if (!chunkExists(world,cx - 1, cz)) return false;
        if (!chunkExists(world,cx - 1, cz + 1)) return false;
        if (!chunkExists(world,cx, cz - 1)) return false;
        if (!chunkExists(world,cx, cz + 1)) return false;
        if (!chunkExists(world,cx + 1, cz - 1)) return false;
        if (!chunkExists(world,cx + 1, cz)) return false;
        if (!chunkExists(world,cx + 1, cz + 1)) return false;
        return true;
    }

    @Override
    public boolean saveChunks(boolean par1, IProgressUpdate par2IProgressUpdate)
    {
        return true;
    }

    @Override
    public boolean unloadQueuedChunks()
    {
        return false;
    }

    public boolean unload100OldestChunks()
    {
        return false;
    }

    @Override
    public boolean canSave()
    {
        return true;
    }

    @Override
    public String makeString()
    {
        return "ChunkProviderRTG";
    }

    @Override
    public List getPossibleCreatures(EnumCreatureType par1EnumCreatureType, int par2, int par3, int par4) {

        BiomeGenBase var5 = this.worldObj.getBiomeGenForCoords(par2, par4);
        return var5 == null ? null : var5.getSpawnableList(par1EnumCreatureType);
    }

    @Override
    public ChunkPosition func_147416_a(World par1World, String par2Str, int par3, int par4, int par5) {

        if (!ConfigRTG.generateStrongholds) {
            return null;
        }
        
        return "Stronghold".equals(par2Str) && this.strongholdGenerator != null ? this.strongholdGenerator.func_151545_a(par1World, par3, par4, par5) : null;
    }

    @Override
    public int getLoadedChunkCount()
    {
        return 0;
    }

    @Override
    public void recreateStructures(int par1, int par2) {

        if (mapFeaturesEnabled) {

            if (ConfigRTG.generateMineshafts) {
                try {
                    mineshaftGenerator.func_151539_a(this, worldObj, par1, par2, (Block[])null);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }

            if (ConfigRTG.generateStrongholds) {
                try {
                    strongholdGenerator.func_151539_a(this, worldObj, par1, par2, (Block[])null);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }

            if (ConfigRTG.generateVillages) {
                try {
                    villageGenerator.func_151539_a(this, worldObj, par1, par2, (Block[])null);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }

            if (ConfigRTG.generateScatteredFeatures) {
                try {
                    scatteredFeatureGenerator.func_151539_a(this, worldObj, par1, par2, (Block[])null);
                }
                catch (Exception e) {
                    if (ConfigRTG.crashOnStructureExceptions) {
                        throw new RuntimeException(e.getMessage());
                    }
                    else {
                        Logger.fatal(e.getMessage(), e);
                    }
                }
            }
        }
	}

    @Override
    public void saveExtraData() {}


    private AnvilChunkLoader chunkLoader;
    private AnvilChunkLoader chunkLoader() {
        if (chunkLoader == null) {
            ChunkProviderServer server = (ChunkProviderServer)(worldObj.getChunkProvider());
            chunkLoader = (AnvilChunkLoader)(server.currentChunkLoader);
        }
        return chunkLoader;
    }

    public Set<Long> serverLoadingChunks() {
        if (this.serverLoadingChunks == null) {
            ChunkProviderServer server = (ChunkProviderServer)(worldObj.getChunkProvider());
            chunkLoader = (AnvilChunkLoader)(server.currentChunkLoader);
            serverLoadingChunks = forServerLoadingChunks.get(server);
        }
        return serverLoadingChunks;
    }
}