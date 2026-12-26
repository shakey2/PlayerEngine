package com.player2.playerengine.util.helpers;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import com.player2.playerengine.PlayerEnginePaths;
import com.player2.playerengine.util.Debug;
import com.player2.playerengine.util.serialization.IFailableConfigFile;
import com.player2.playerengine.util.serialization.IListConfigFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Scanner;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.player2.playerengine.util.serialization.gson.BlockPosTypeAdapter;
import com.player2.playerengine.util.serialization.gson.ChunkPosTypeAdapter;
import com.player2.playerengine.util.serialization.gson.ItemListTypeAdapter;
import com.player2.playerengine.util.serialization.gson.Vec3dTypeAdapter;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

public class ConfigHelper {
   private static final HashMap<String, Runnable> loadedConfigs = new HashMap<>();

   private static final Gson GSON = new GsonBuilder()
           .setPrettyPrinting()
           .registerTypeAdapter(BlockPos.class, new BlockPosTypeAdapter())
           .registerTypeAdapter(ChunkPos.class, new ChunkPosTypeAdapter())
           .registerTypeAdapter(Vec3.class, new Vec3dTypeAdapter())
           .registerTypeAdapter(new TypeToken<List<Item>>() {}.getType(), new ItemListTypeAdapter())
           .create();

   private static File getConfigFile(String path) {
      return PlayerEnginePaths.root().resolve(path).toFile();
   }

   public static void reloadAllConfigs() {
      for (Runnable config : loadedConfigs.values()) {
         config.run();
      }
   }

   public static void registerReload(String path, Runnable onReload) {
      if (path == null || onReload == null) {
         return;
      }
      loadedConfigs.put(path, onReload);
   }

   /** What {@link #readConfig} found. */
   public enum ReadState { LOADED, MISSING, EMPTY, FAILED }

   /** {@code config} is null unless the state is {@code LOADED}. */
   public record ReadResult<T>(ReadState state, T config) {
   }

   public static <T> T getConfig(String path, Supplier<T> getDefault, Class<T> classToLoad) {
      T result = getDefault.get();
      ReadResult<T> read = readConfig(path, classToLoad);
      if (read.state() == ReadState.LOADED) {
         result = read.config();
      } else if (read.state() != ReadState.MISSING && result instanceof IFailableConfigFile failable) {
         failable.onFailLoad();
      }
      if (read.state() != ReadState.FAILED) {
         saveConfig(path, result);
      }
      return result;
   }

   /** Reads the file and writes nothing. Only a file that is surely not there counts as missing. */
   public static <T> ReadResult<T> readConfig(String path, Class<T> classToLoad) {
      File loadFrom = getConfigFile(path);
      if (Files.notExists(loadFrom.toPath())) {
         return new ReadResult<>(ReadState.MISSING, null);
      }
      try (FileReader reader = new FileReader(loadFrom)) {
         T loaded = GSON.fromJson(reader, classToLoad);
         if (loaded != null) {
            return new ReadResult<>(ReadState.LOADED, loaded);
         }
         Debug.logWarning("Config at " + path + " deserialized to null.");
         return new ReadResult<>(ReadState.EMPTY, null);
      } catch (JsonParseException e) {
         Debug.logError(
                 "Failed to parse Config file of type "
                         + classToLoad.getSimpleName()
                         + " at "
                         + path
                         + ". JSON Error Message: "
                         + e.getMessage()
         );
         e.printStackTrace();
         return new ReadResult<>(ReadState.FAILED, null);
      } catch (IOException e) {
         Debug.logError("Failed to read Config at " + path + ".");
         e.printStackTrace();
         return new ReadResult<>(ReadState.FAILED, null);
      }
   }

   public static <T> void saveConfig(String path, T config) {
      saveConfigChecked(path, config);
   }

   public static <T> boolean saveConfigChecked(String path, T config) {
      File configFile = getConfigFile(path);
      Path target = configFile.toPath();
      Path temp = null;
      try {
         Path parent = target.getParent();
         Files.createDirectories(parent);
         temp = Files.createTempFile(parent, configFile.getName() + ".", ".tmp");
         Files.writeString(temp, GSON.toJson(config), StandardCharsets.UTF_8);
         try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
         } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
         }
         return true;
      } catch (IOException e) {
         handleIOException(e);
         return false;
      } finally {
         if (temp != null) {
            try {
               Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
         }
      }
   }

   public static <T> T copyConfig(T config, Class<T> configType) {
      if (config == null || configType == null) {
         return null;
      }
      return GSON.fromJson(GSON.toJson(config), configType);
   }

   public static <T> void loadConfig(String path, Supplier<T> getDefault, Class<T> classToLoad, Consumer<T> onReload) {
      T config = getConfig(path, getDefault, classToLoad);
      registerReload(path, () -> onReload.accept(getConfig(path, getDefault, classToLoad)));
      onReload.accept(config);
   }

   private static void createParentDirectories(File file) {
      try {
         Path parentPath = file.getParentFile().toPath();
         Files.createDirectories(parentPath);
      } catch (IOException var2) {
         System.err.println("Failed to create parent directories: " + var2.getMessage());
      }
   }

   private static void handleIOException(IOException exception) {
      String errorMessage = "An IOException occurred: " + exception.getMessage();
      System.err.println(errorMessage);
   }

   private static <T extends IListConfigFile> T getListConfig(String path, Supplier<T> getDefault) {
      IListConfigFile iListConfigFile = getDefault.get();
      iListConfigFile.onLoadStart();
      File configFile = getConfigFile(path);
      if (!configFile.exists()) {
         return (T)iListConfigFile;
      } else {
         try {
            FileInputStream fis = new FileInputStream(configFile);

            try {
               Scanner scanner = new Scanner(fis);

               try {
                  while (scanner.hasNextLine()) {
                     String line = trimComment(scanner.nextLine()).trim();
                     if (!line.isEmpty()) {
                        iListConfigFile.addLine(line);
                     }
                  }

                  scanner.close();
               } catch (Throwable var10) {
                  try {
                     scanner.close();
                  } catch (Throwable var9) {
                     var10.addSuppressed(var9);
                  }

                  throw var10;
               }

               fis.close();
               return (T)iListConfigFile;
            } catch (Throwable var11) {
               try {
                  fis.close();
               } catch (Throwable var8) {
                  var11.addSuppressed(var8);
               }

               throw var11;
            }
         } catch (IOException var12) {
            var12.printStackTrace();
            return null;
         }
      }
   }

   public static <T extends IListConfigFile> void loadListConfig(String path, Supplier<T> getDefault, Consumer<T> onReload) {
      T result = getListConfig(path, getDefault);
      registerReload(path, () -> onReload.accept(getListConfig(path, getDefault)));
      onReload.accept(result);
   }

   private static String trimComment(String line) {
      int poundIndex = line.indexOf(35);
      return poundIndex == -1 ? line : line.substring(0, poundIndex);
   }

   public static void ensureCommentedListFileExists(String path, String startingComment) {
      File configFile = getConfigFile(path);
      if (!configFile.exists()) {
         StringBuilder commentBuilder = new StringBuilder();

         for (String line : startingComment.split("\\r?\\n")) {
            if (!line.isEmpty()) {
               commentBuilder.append("# ").append(line).append("\n");
            }
         }

         try {
            Files.write(configFile.toPath(), commentBuilder.toString().getBytes());
         } catch (IOException var8) {
            handleException(var8);
         }
      }
   }

   private static void handleException(IOException exception) {
      System.err.println("An error occurred: " + exception.getMessage());
   }
}
