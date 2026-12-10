
package rtg.world.gen;

import net.minecraft.world.biome.BiomeGenBase;
import net.minecraft.world.biome.WorldChunkManager;
import rtg.util.CellNoise;
import rtg.util.LongTimedCache;
import rtg.util.OpenSimplexNoise;
import rtg.util.TimeTracker;
import rtg.world.biome.BiomeAnalyzer;
import rtg.world.biome.RTGBiomeProvider;
import rtg.world.biome.realistic.RealisticBiomeBase;

/**
 *
 * @author Zeno410
 */
public class LandscapeGenerator {
    private final int sampleSize = 8;
    private final int sampleArraySize;
    private final int[] biomeData;
    private int[][] columnSamples;
    private float[][] columnWeights;
    private final OpenSimplexNoise simplex;
    private final CellNoise cell;
    private float [] weightedBiomes = new float [BiomeGenBase.getBiomeGenArray().length];
    private final int[] touchedBiomes = new int[512];
    private final int[] biomeIndicesScratch = new int[256];
    private BiomeGenBase[] biomeColumnScratch;
    private BiomeAnalyzer analyzer = new BiomeAnalyzer();
    private LongTimedCache<ChunkLandscape> storage = new LongTimedCache<ChunkLandscape>(60*1000);
    
    public LandscapeGenerator(OpenSimplexNoise simplex, CellNoise cell) {
        sampleArraySize = sampleSize * 2 + 5;
        biomeData = new int[sampleArraySize * sampleArraySize];
        this.simplex = simplex;
        this.cell = cell;
        setWeightings();
    }

    public static String biomeLayoutActivity = "Biome Layout";
    private static String rtgNoise = "RTG Noise";

    private void setWeightings() {
        int samples = sampleArraySize * sampleArraySize;
        columnSamples = new int[256][];
        columnWeights = new float[256][];
        int[] ids = new int[samples];
        float[] weights = new float[samples];
        float limit = (float)Math.pow((56f*56f),.7);
        for (int i = 0; i < 16; i++) {
            for (int j=0; j<16; j++) {
                int count = 0;
                for (int mapX = 0 ; mapX < sampleArraySize; mapX ++) {
                    for (int mapZ = 0 ; mapZ < sampleArraySize; mapZ ++) {
                        float xDist = (i - chunkCoordinate(mapX));
                        float yDist = (j - chunkCoordinate(mapZ));
                        float distanceSquared = xDist*xDist + yDist*yDist;
                        float distance = (float)Math.pow(distanceSquared,.7);
                        float weight = 1f - distance/limit;
                        if (weight > 0f) {
                            ids[count] = mapX * sampleArraySize + mapZ;
                            weights[count] = weight;
                            count++;
                        }
                    }
                }
                int column = i * 16 + j;
                columnSamples[column] = new int[count];
                columnWeights[column] = new float[count];
                System.arraycopy(ids, 0, columnSamples[column], 0, count);
                System.arraycopy(weights, 0, columnWeights[column], 0, count);
            }
        }
    }

    private int chunkCoordinate(int biomeMapCoordinate) {
        return (biomeMapCoordinate - sampleSize)*8;
    }

    public int getBiomeDataAt(RTGBiomeProvider cmr, int worldX, int worldY) {
        int chunkX = worldX&15;
        int chunkY = worldY&15;
        ChunkLandscape target = this.landscape(cmr, worldX-chunkX, worldY-chunkY);
        return target.biome[chunkX*16+chunkY].baseBiome.biomeID;
    }

    public synchronized ChunkLandscape landscape(RTGBiomeProvider cmr, int worldX, int worldY) {
        long location = LongTimedCache.pack(worldX, worldY);
        ChunkLandscape preExisting = this.storage.get(location);
        if (preExisting != null) return preExisting;
        ChunkLandscape result = new ChunkLandscape();
        getNewerNoise(cmr, worldX, worldY, result);
        int [] biomeIndices = biomeIndicesFor(cmr, worldX, worldY);
        analyzer.newRepair(biomeIndices, result.biome, this.biomeData, this.sampleSize, result.noise,result.river);//-cmr.getRiverStrength(cx * 16 + 7, cy * 16 + 7));
        storage.put(location, result);
        return result;
    }

    /**
     * Chunk-aligned biome ids from the biome cache, without building a fresh int[] or walking the
     * column one block at a time. Same layout as {@link RTGBiomeProvider#getBiomesGens}.
     */
    private int[] biomeIndicesFor(RTGBiomeProvider cmr, int worldX, int worldY) {
        if (cmr instanceof WorldChunkManager) {
            biomeColumnScratch = ((WorldChunkManager) cmr).getBiomeGenAt(biomeColumnScratch, worldX, worldY, 16, 16, true);
            for (int i = 0; i < 256; i++) {
                BiomeGenBase biome = biomeColumnScratch[i];
                if (biome == null) {
                    biome = cmr.getBiomeGenAt(worldX + (i & 15), worldY + (i >> 4));
                }
                biomeIndicesScratch[i] = biome.biomeID;
            }
            return biomeIndicesScratch;
        }
        return cmr.getBiomesGens(worldX, worldY, 16, 16);
    }

    private synchronized void getNewerNoise(RTGBiomeProvider cmr, int x, int y,ChunkLandscape landscape) {
        // get area biome map
        TimeTracker.manager.start(rtgNoise);
        TimeTracker.manager.start(biomeLayoutActivity);
        for(int i = -sampleSize; i < sampleSize + 5; i++)
    	{
    		for(int j = -sampleSize; j < sampleSize + 5; j++)
    		{
    			biomeData[(i + sampleSize) * sampleArraySize + (j + sampleSize)] = cmr.getBiomeDataAt(x + ((i * 8)), y + ((j * 8))).baseBiome.biomeID;
    		}
    	}

        TimeTracker.manager.stop(biomeLayoutActivity);
    	float river;

        // fill the old smallRender
        for (int i = 0; i < 16; i++) {
            for (int j=0; j<16; j++) {
                int column = i * 16 + j;
                int[] samples = columnSamples[column];
                float[] weights = columnWeights[column];
                int touchedCount = 0;
                float totalWeight = 0;
                for (int s = 0; s < samples.length; s++) {
                    float weight = weights[s];
                    int biome = biomeData[samples[s]];
                    float current = weightedBiomes[biome];
                    if (current == 0f) {
                        touchedBiomes[touchedCount++] = biome;
                    }
                    weightedBiomes[biome] = current + weight;
                    totalWeight += weight;
                }
                for (int t = 0; t < touchedCount; t++) {
                    weightedBiomes[touchedBiomes[t]] /= totalWeight;
                }

    			river = cmr.getRiverStrength(x + i, y + j);
                landscape.river[column] = -river;
                float totalBorder = 0f;
                float columnNoise = 0f;

    			for(int k = 0; k < 256; k++)
    			{
    				if(weightedBiomes[k] > 0f)
    				{
                        totalBorder += weightedBiomes[k];
    					columnNoise += RealisticBiomeBase.getBiome(k).
                                rNoise(simplex, cell, x + i, y + j, weightedBiomes[k], river + 1f) * weightedBiomes[k];
                        // 0 for the next column
                        weightedBiomes[k] = 0f;
    				}
    			}
                // Drop any extended-id residue so the next column starts clean.
                for (int t = 0; t < touchedCount; t++) {
                    weightedBiomes[touchedBiomes[t]] = 0f;
                }
                if (totalBorder <.999||totalBorder>1.001) throw new RuntimeException("" + totalBorder);
                landscape.noise[column] = columnNoise;
            }
        }

        TimeTracker.manager.stop(rtgNoise);
    	return;

    }

}
