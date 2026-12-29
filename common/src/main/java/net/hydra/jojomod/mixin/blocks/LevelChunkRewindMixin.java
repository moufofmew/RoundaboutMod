package net.hydra.jojomod.mixin.blocks;

import net.hydra.jojomod.event.SavedArea;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunk.class)
public abstract class LevelChunkRewindMixin {
    @Inject(method = "setBlockState", at = @At("HEAD"))
    private void roundabout$recordBlock(BlockPos pos, BlockState state, boolean moved, CallbackInfoReturnable<BlockState> cir) {
        SavedArea.onBlockChange((LevelChunk) (Object) this, pos, state);
    }
}
