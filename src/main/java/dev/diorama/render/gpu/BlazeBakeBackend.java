//? if >=26.2 {
package dev.diorama.render.gpu;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
//? if >=26.4 {
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
//?}
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.diorama.Diorama;
import dev.diorama.Projection;
import dev.diorama.bake.GpuMesher;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import static dev.diorama.render.gpu.GpuTileBaker.CASTER_BYTES;
import static dev.diorama.render.gpu.GpuTileBaker.FACE_BYTES;
import static dev.diorama.render.gpu.GpuTileBaker.SCENE;
import static dev.diorama.render.gpu.GpuTileBaker.SHADOW_SIZE;
import static dev.diorama.render.gpu.GpuTileBaker.SKY_CORNER_BYTES;
import static dev.diorama.render.gpu.GpuTileBaker.SKY_HEIGHT;
import static dev.diorama.render.gpu.GpuTileBaker.SKY_WIDTH;
import static dev.diorama.render.gpu.GpuTileBaker.UBO_SIZE;
import static dev.diorama.render.gpu.GpuTileBaker.VOXEL_HEIGHT;
import static dev.diorama.render.gpu.GpuTileBaker.VOXEL_WIDTH;

/**
 * Bakes through Minecraft's own GPU layer, which from 26.2 can express everything a bake needs
 * and runs on OpenGL and Vulkan alike. Pipelines aren't registered: they compile the first time
 * they're used, so a broken shader only sends tiles back to the tracer.
 */
final class BlazeBakeBackend implements BakeBackend {
	private @Nullable Targets targets;
	private long timestampSlot;

	private static final VertexFormat CORNER = VertexFormat.builder(0)
		.addAttribute("Corner", GpuFormat.RGBA8_UNORM)
		.build();
	private static final VertexFormat FACE = VertexFormat.builder(1)
		.addAttribute("Cell", GpuFormat.RGBA16_SINT)
		.addAttribute("Color", GpuFormat.RGBA8_UNORM)
		.addAttribute("Occlusion", GpuFormat.RGBA8_UNORM)
		.addAttribute("FaceLight", GpuFormat.RGBA8_UNORM)
		.addAttribute("SkyCorners", GpuFormat.RGBA32_SINT)
		.addAttribute("Box", GpuFormat.RG32_SINT)
		.addAttribute("Haze", GpuFormat.RGBA32_SINT)
		.build();
	private static final VertexFormat CASTER = VertexFormat.builder(1)
		.addAttribute("Cell", GpuFormat.RGBA16_SINT)
		.addAttribute("Box", GpuFormat.RG32_SINT)
		.build();
	private static final VertexFormat SKY_CORNER = VertexFormat.builder(0)
		.addAttribute("SkyCorner", GpuFormat.RGBA16_SINT)
		.build();

	private static final BindGroupLayout BAKE = BindGroupLayout.builder().withUniform("DioramaBake", UniformType.UNIFORM_BUFFER).build();
	private static final BindGroupLayout SHADOW_MAP = samplers("ShadowMap");
	private static final BindGroupLayout SKY = samplers("Sky");
	private static final BindGroupLayout VOXELS = samplers("Voxels");
	private static final BindGroupLayout SCENE_SAMPLERS = samplers("SceneColor", "SceneDepth", "SceneAux", "Tint", "WaterColor", "WaterDepth");

	// The few calls 26.2 spells differently from 26.3.

	private static BindGroupLayout samplers(String... names) {
		BindGroupLayout.Builder builder = BindGroupLayout.builder();
		for (String name : names) {
			//? if >=26.3 {
			builder.withUniform(name, UniformType.COMBINED_IMAGE_SAMPLER);
			//?} else {
			/*builder.withSampler(name);
			*///?}
		}
		return builder.build();
	}

	private static void bind(RenderPass pass, String name, GpuTextureView view, GpuSampler sampler) {
		//? if >=26.3 {
		pass.setUniform(name, view, sampler);
		//?} else {
		/*pass.bindTexture(name, view, sampler);
		*///?}
	}

	/**
	 * 26.2 gives every pipeline and pass a colour target, and sizes a pass by its first one, so a
	 * depth-only pass there draws into a stand-in target it never writes.
	 */
	private static RenderPipeline.Builder depthOnly(RenderPipeline.Builder builder) {
		//? if <26.3 {
		/*builder.withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.R8_UNORM, ColorTargetState.WRITE_NONE));
		*///?}
		return builder;
	}

	//? if >=26.4 {
	// From 26.4 a pass names its attachments' formats, colours first and depth last, and a pipeline
	// compiles for those: its colour targets no longer say their format.
	private static final RenderPassLayout SKY_LAYOUT = RenderPassLayout.simple("Diorama bake sky", GpuFormat.R8_UNORM);
	private static final RenderPassLayout SHADOW_LAYOUT = RenderPassLayout.simple("Diorama bake shadow", GpuFormat.D32_FLOAT);
	private static final RenderPassLayout SCENE_LAYOUT = RenderPassLayout.simple("Diorama bake scene", GpuFormat.RGBA16_FLOAT, GpuFormat.RGBA16_FLOAT, GpuFormat.D32_FLOAT);
	private static final RenderPassLayout COLOR_DEPTH_LAYOUT = RenderPassLayout.simple("Diorama bake colour and depth", GpuFormat.RGBA16_FLOAT, GpuFormat.D32_FLOAT);
	private static final RenderPassLayout COMPOSITE_LAYOUT = RenderPassLayout.simple("Diorama bake composite", GpuFormat.RGBA8_UNORM, GpuFormat.RG8_UNORM);

	/** The pass each pipeline draws in. */
	private static RenderPassLayout layout(RenderPipeline pipeline) {
		if (pipeline == SKY_PASS) {
			return SKY_LAYOUT;
		} else if (pipeline == SHADOW) {
			return SHADOW_LAYOUT;
		} else if (pipeline == OPAQUE) {
			return SCENE_LAYOUT;
		} else if (pipeline == COMPOSITE) {
			return COMPOSITE_LAYOUT;
		}
		return COLOR_DEPTH_LAYOUT;
	}
	//?}

	/** Whether the pipeline compiled; compiles it the first time. */
	private static boolean ready(RenderPipeline pipeline) {
		//? if >=26.4 {
		return RenderSystem.getCompiledPipelineNullable(pipeline, layout(pipeline).subpass(0)) != null;
		//?} else if >=26.3 {
		/*return RenderSystem.getCompiledPipelineNullable(pipeline) != null;
		*///?} else {
		/*return RenderSystem.getDevice().precompilePipeline(pipeline).isValid();
		*///?}
	}

	private static void use(RenderPass pass, RenderPipeline pipeline) {
		//? if >=26.4 {
		pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline, pass.activeSubpass()));
		//?} else if >=26.3 {
		/*pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
		*///?} else {
		/*pass.setPipeline(pipeline);
		*///?}
	}

	/** A pass over several targets of one size. */
	private static final class Pass {
		private final java.util.function.Supplier<String> label;
		private final java.util.List<GpuTextureView> colors = new java.util.ArrayList<>();
		private final java.util.List<Optional<org.joml.Vector4fc>> clears = new java.util.ArrayList<>();
		private @Nullable GpuTextureView depth;
		private OptionalDouble depthClear = OptionalDouble.empty();

		Pass(java.util.function.Supplier<String> label) {
			this.label = label;
		}

		Pass color(GpuTextureView view, Optional<org.joml.Vector4fc> clear) {
			this.colors.add(view);
			this.clears.add(clear);
			return this;
		}

		Pass depth(GpuTextureView view, OptionalDouble clear) {
			this.depth = view;
			this.depthClear = clear;
			return this;
		}

		RenderPass open(CommandEncoder encoder, int size) {
			//? if >=26.4 {
			// The layout from the attachments' own formats: equal layouts share compiled pipelines.
			GpuFormat[] formats = new GpuFormat[this.colors.size() + (this.depth != null ? 1 : 0)];
			for (int i = 0; i < this.colors.size(); i++) {
				formats[i] = this.colors.get(i).texture().getFormat();
			}
			if (this.depth != null) {
				formats[formats.length - 1] = this.depth.texture().getFormat();
			}
			RenderPassDescriptor.Builder d = RenderPassDescriptor.builder(this.label, RenderPassLayout.simple(this.label.get(), formats[0], java.util.Arrays.copyOfRange(formats, 1, formats.length)));
			for (int i = 0; i < this.colors.size(); i++) {
				Optional<org.joml.Vector4fc> clear = this.clears.get(i);
				if (clear.isPresent()) {
					d.withAttachment(this.colors.get(i), clear.get());
				} else {
					d.withAttachment(this.colors.get(i));
				}
			}
			if (this.depth != null) {
				if (this.depthClear.isPresent()) {
					d.withAttachment(this.depth, (float) this.depthClear.getAsDouble());
				} else {
					d.withAttachment(this.depth);
				}
			}
			return encoder.createRenderPass(d.build());
			//?} else if >=26.3 {
			/*RenderPassDescriptor.Builder d = RenderPassDescriptor.builder(this.label);
			for (int i = 0; i < this.colors.size(); i++) {
				d.withColorAttachment(this.colors.get(i), this.clears.get(i));
			}
			if (this.depth != null) {
				d.withDepthAttachment(this.depth, this.depthClear);
			}
			return encoder.createRenderPass(d.build());
			*///?} else {
			/*RenderPassDescriptor d = RenderPassDescriptor.create(this.label);
			for (int i = 0; i < this.colors.size(); i++) {
				d = d.withColorAttachment(this.colors.get(i), this.clears.get(i));
			}
			if (this.depth != null) {
				d = d.withDepthAttachment(this.depth, this.depthClear);
			}
			return encoder.createRenderPass(d.withRenderArea(new RenderPass.RenderArea(0, 0, size, size)));
			*///?}
		}
	}

	private static ColorTargetState target(GpuFormat format) {
		//? if >=26.4 {
		// The format is the pass's from 26.4.
		return new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL);
		//?} else {
		/*return new ColorTargetState(Optional.empty(), format, ColorTargetState.WRITE_ALL);
		*///?}
	}

	// Not registered: compiled the first time they're used, so a broken shader only sends tiles back to the tracer.
	private static final RenderPipeline SKY_PASS = depthRange(RenderPipeline.builder())
		.withLocation(Diorama.id("pipeline/bake_sky"))
		.withVertexShader(Diorama.id("core/bake"))
		.withFragmentShader(Diorama.id("core/bake"))
		.withShaderDefine("SKY_PASS")
		.withBindGroupLayout(BAKE)
		.withBindGroupLayout(VOXELS)
		.withVertexBinding(0, SKY_CORNER)
		.withColorTargetState(target(GpuFormat.R8_UNORM))
		.withPrimitiveTopology(PrimitiveTopology.POINTS)
		.withCull(false)
		.build();
	private static final RenderPipeline SHADOW = depthOnly(faces("bake_shadow", "SHADOW", CASTER))
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build();
	private static final RenderPipeline OPAQUE = faces("bake_opaque", null, FACE)
		.withBindGroupLayout(SHADOW_MAP)
		.withBindGroupLayout(SKY)
		.withBindGroupLayout(VOXELS)
		.withColorTargetState(0, target(GpuFormat.RGBA16_FLOAT))
		.withColorTargetState(1, target(GpuFormat.RGBA16_FLOAT))
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build();
	// Near to far: each face adds its colour times what the ones in front let through (the
	// target's alpha), and lets through less behind it.
	private static final RenderPipeline TINTED = faces("bake_tinted", "TINTED", FACE)
		.withBindGroupLayout(SHADOW_MAP)
		.withBindGroupLayout(SKY)
		//? if >=26.4 {
		.withColorTargetState(new ColorTargetState(
			Optional.of(new BlendFunction(BlendFactor.DST_ALPHA, BlendFactor.ONE, BlendFactor.ZERO, BlendFactor.ONE_MINUS_SRC_ALPHA)),
			ColorTargetState.WRITE_ALL
		))
		//?} else {
		/*.withColorTargetState(new ColorTargetState(
			Optional.of(new BlendFunction(BlendFactor.DST_ALPHA, BlendFactor.ONE, BlendFactor.ZERO, BlendFactor.ONE_MINUS_SRC_ALPHA)),
			GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL
		))
		*///?}
		.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
		.build();
	private static final RenderPipeline WATER = faces("bake_water", "WATER", FACE)
		.withBindGroupLayout(SHADOW_MAP)
		.withBindGroupLayout(SKY)
		.withBindGroupLayout(VOXELS)
		.withColorTargetState(target(GpuFormat.RGBA16_FLOAT))
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build();
	private static final RenderPipeline COMPOSITE = depthRange(RenderPipeline.builder())
		.withLocation(Diorama.id("pipeline/bake_composite"))
		.withVertexShader(Diorama.id("core/bake_composite"))
		.withFragmentShader(Diorama.id("core/bake_composite"))
		.withBindGroupLayout(BAKE)
		.withBindGroupLayout(SCENE_SAMPLERS)
		.withColorTargetState(0, ColorTargetState.DEFAULT)
		.withColorTargetState(1, target(GpuFormat.RG8_UNORM))
		.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
		.build();

	private static RenderPipeline.Builder faces(String name, @Nullable String define, VertexFormat instances) {
		RenderPipeline.Builder builder = RenderPipeline.builder()
			.withLocation(Diorama.id("pipeline/" + name))
			.withVertexShader(Diorama.id("core/bake"))
			.withFragmentShader(Diorama.id("core/bake"))
			.withBindGroupLayout(BAKE)
			.withVertexBinding(0, CORNER)
			.withVertexBinding(1, instances)
			.withPrimitiveTopology(PrimitiveTopology.QUADS)
			.withCull(false);
		if (define != null) {
			builder.withShaderDefine(define);
		}
		return depthRange(builder);
	}

	/** 26.3 tells shaders how its depth range runs; 26.2 leaves it to the pipeline. */
	private static RenderPipeline.Builder depthRange(RenderPipeline.Builder builder) {
		//? if <26.3 {
		/*if (RenderSystem.getDevice().getDeviceInfo().isZZeroToOne()) {
			builder.withShaderDefine("DIORAMA_DEPTH_ZERO_TO_ONE");
		}
		*///?}
		return builder;
	}

	private @Nullable String device;

	@Override
	public @Nullable String device() {
		if (this.device == null) {
			var info = RenderSystem.getDevice().getDeviceInfo();
			this.device = info.name() + " (" + info.vendorName() + ", " + info.backendName() + " " + info.driverInfo() + ")";
			Diorama.LOGGER.info("GPU baking on {}", this.device);
		}
		return this.device;
	}

	@Override
	public boolean draw(GpuTileBaker.Job job) {
		long start = System.nanoTime();
		if (!ready(SKY_PASS) || !ready(SHADOW) || !ready(OPAQUE) || !ready(TINTED) || !ready(WATER) || !ready(COMPOSITE)) {
			return false;
		}
		GpuDevice device = RenderSystem.getDevice();
		CommandEncoder encoder = device.createCommandEncoder();
		Targets t = targets();
		int slot = (int) (timestampSlot++ % (Targets.TIMESTAMPS / 2)) * 2;
		encoder.writeTimestamp(t.timestamps, slot);
		if (job.voxels != null && job.voxelRows > 0) {
			//? if >=26.3 {
			encoder.writeToTexture(t.voxels, job.voxels, 0, 0, 0, 0, VOXEL_WIDTH, job.voxelRows);
			//?} else {
			/*// 26.2's OpenGL writeToTexture sends every texture as bytes, which scrambles these 32-bit
			// words; a copy from a buffer sends the texture's own type.
			GpuBufferSlice upload = t.voxelUpload.slice(0, (long) job.voxelRows * VOXEL_WIDTH * 4);
			encoder.writeToBuffer(upload, job.voxels);
			encoder.copyBufferToTexture(upload, 0, 0, VOXEL_WIDTH, job.voxelRows, t.voxels, 0, 0, VOXEL_WIDTH, job.voxelRows, 0, 0);
			*///?}
		}

		// A buffer from the kept ones, until the task that reads the bake's pixels back gives it back.
		GpuBuffer taken = null;
		try {
			// The bake's data in one buffer: the uniforms, then the faces, casters and sky corners.
			long faceBytes = (long) job.faceCount() * FACE_BYTES;
			long casterBytes = (long) job.casterCount * CASTER_BYTES;
			long skyBytes = (long) job.skyCornerCount * SKY_CORNER_BYTES;
			long facesAt = UBO_SIZE;
			long castersAt = facesAt + faceBytes;
			long skyAt = castersAt + casterBytes;
			GpuBuffer data;
			if (t.drawsFromMapped) {
				taken = data = t.mapped.take(device, skyAt + skyBytes);
				try (GpuBufferSlice.MappedView view = data.map(0, skyAt + skyBytes, false, true)) {
					long to = MemoryUtil.memAddress(view.data());
					MemoryUtil.memCopy(MemoryUtil.memAddress(job.uniforms), to, UBO_SIZE);
					MemoryUtil.memCopy(MemoryUtil.memAddress(job.faces), to + facesAt, faceBytes);
					MemoryUtil.memCopy(MemoryUtil.memAddress(job.casters), to + castersAt, casterBytes);
					if (job.skyCorners != null) {
						MemoryUtil.memCopy(MemoryUtil.memAddress(job.skyCorners), to + skyAt, skyBytes);
					}
				}
			} else {
				data = t.written(device, skyAt + skyBytes);
				encoder.writeToBuffer(data.slice(0, UBO_SIZE), job.uniforms);
				if (faceBytes > 0) {
					encoder.writeToBuffer(data.slice(facesAt, faceBytes), job.faces);
				}
				if (casterBytes > 0) {
					encoder.writeToBuffer(data.slice(castersAt, casterBytes), job.casters);
				}
				if (skyBytes > 0) {
					encoder.writeToBuffer(data.slice(skyAt, skyBytes), job.skyCorners);
				}
			}
			GpuBufferSlice ubo = data.slice(0, UBO_SIZE);
			RenderSystem.AutoStorageIndexBuffer quads = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
			GpuBuffer indices = quads.getBuffer(6);
			IndexType indexType = quads.type();
			GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
			long opaqueBytes = (long) job.opaqueCount * FACE_BYTES;
			long tintedBytes = (long) job.tintedCount * FACE_BYTES;
			long waterBytes = (long) job.waterCount * FACE_BYTES;

			if (job.skyCornerCount > 0) {
				//? if >=26.4 {
				try (RenderPass pass = encoder.createRenderPass(() -> "Diorama bake sky", SKY_LAYOUT, t.skyView, Optional.empty())) {
				//?} else {
				/*try (RenderPass pass = encoder.createRenderPass(() -> "Diorama bake sky", t.skyView, Optional.empty())) {
				*///?}
					use(pass, SKY_PASS);
					pass.setUniform("DioramaBake", ubo);
					bind(pass, "Voxels", t.voxelsView, t.voxelSampler);
					pass.setVertexBuffer(0, data.slice(skyAt, skyBytes));
					pass.draw(job.skyCornerCount, 1, 0, 0);
				}
			}
			// A pass with nothing to draw isn't run: the shaders know not to read its target (Has, in bake.glsl).
			if (job.casterCount > 0) {
				Pass shadowPass = new Pass(() -> "Diorama bake shadow").depth(t.shadowView, OptionalDouble.of(0.0));
				//? if <26.3 {
				/*shadowPass.color(t.shadowStandInView, Optional.empty());
				*///?}
				try (RenderPass pass = shadowPass.open(encoder, SHADOW_SIZE)) {
					use(pass, SHADOW);
					pass.setUniform("DioramaBake", ubo);
					pass.setVertexBuffer(0, t.corners.slice());
					pass.setVertexBuffer(1, data.slice(castersAt, casterBytes));
					pass.setIndexBuffer(indices, indexType);
					pass.drawIndexed(6, job.casterCount, 0, 0, 0);
				}
			}
			try (RenderPass pass = new Pass(() -> "Diorama bake scene")
				.color(t.sceneColorView, Optional.of(VOID))
				.color(t.sceneAuxView, Optional.of(CLEAR))
				.depth(t.sceneDepthView, OptionalDouble.of(0.0))
				.open(encoder, SCENE)) {
				if (job.opaqueCount > 0) {
					use(pass, OPAQUE);
					pass.setUniform("DioramaBake", ubo);
					bind(pass, "ShadowMap", t.shadowView, nearest);
					bind(pass, "Sky", t.skyView, nearest);
					// Under a roof, for the shadows the shadow map misses.
					bind(pass, "Voxels", t.voxelsView, t.voxelSampler);
					pass.setVertexBuffer(0, t.corners.slice());
					pass.setIndexBuffer(indices, indexType);
					pass.setVertexBuffer(1, data.slice(facesAt, opaqueBytes));
					pass.drawIndexed(6, job.opaqueCount, 0, 0, 0);
				}
			}
			if (job.tintedCount > 0) {
				// Plants and glass have their own pass: blending differently per target needs a
				// Vulkan feature Minecraft doesn't turn on.
				try (RenderPass pass = new Pass(() -> "Diorama bake tint")
					.color(t.tintView, Optional.of(NO_TINT))
					.depth(t.sceneDepthView, OptionalDouble.empty())
					.open(encoder, SCENE)) {
					use(pass, TINTED);
					pass.setUniform("DioramaBake", ubo);
					bind(pass, "ShadowMap", t.shadowView, nearest);
					bind(pass, "Sky", t.skyView, nearest);
					pass.setVertexBuffer(0, t.corners.slice());
					pass.setIndexBuffer(indices, indexType);
					pass.setVertexBuffer(1, data.slice(facesAt + opaqueBytes, tintedBytes));
					pass.drawIndexed(6, job.tintedCount, 0, 0, 0);
				}
			}
			if (job.waterCount > 0) {
				//? if >=26.4 {
				try (RenderPass pass = encoder.createRenderPass(
					() -> "Diorama bake water", COLOR_DEPTH_LAYOUT, t.waterColorView, Optional.of(CLEAR), t.waterDepthView, OptionalDouble.of(0.0)
				)) {
				//?} else {
				/*try (RenderPass pass = encoder.createRenderPass(
					() -> "Diorama bake water", t.waterColorView, Optional.of(CLEAR), t.waterDepthView, OptionalDouble.of(0.0)
				)) {
				*///?}
					use(pass, WATER);
					pass.setUniform("DioramaBake", ubo);
					bind(pass, "ShadowMap", t.shadowView, nearest);
					bind(pass, "Sky", t.skyView, nearest);
					// For the shadows the shadow map misses, as on the ground.
					bind(pass, "Voxels", t.voxelsView, t.voxelSampler);
					pass.setVertexBuffer(0, t.corners.slice());
					pass.setIndexBuffer(indices, indexType);
					pass.setVertexBuffer(1, data.slice(facesAt + opaqueBytes + tintedBytes, waterBytes));
					pass.drawIndexed(6, job.waterCount, 0, 0, 0);
				}
			}
			try (RenderPass pass = new Pass(() -> "Diorama bake composite")
				.color(t.outputView, Optional.empty())
				.color(t.outputInfoView, Optional.empty())
				.open(encoder, Projection.TILE_PIXELS)) {
				use(pass, COMPOSITE);
				pass.setUniform("DioramaBake", ubo);
				bind(pass, "SceneColor", t.sceneColorView, nearest);
				bind(pass, "SceneDepth", t.sceneDepthView, nearest);
				bind(pass, "SceneAux", t.sceneAuxView, nearest);
				bind(pass, "Tint", t.tintView, nearest);
				bind(pass, "WaterColor", t.waterColorView, nearest);
				bind(pass, "WaterDepth", t.waterDepthView, nearest);
				pass.draw(3, 1, 0, 0);
			}

			int size = Projection.TILE_PIXELS;
			GpuBuffer readback = device.createBuffer(() -> "Diorama bake readback", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) size * size * 4);
			boolean wantsInfo = job.mesh.overlays != null;
			// The sky view's block light shares the overlays' texture, two bytes a pixel.
			boolean wantsLight = !job.mesh.lit;
			GpuBuffer infoReadback = wantsInfo || wantsLight
				? device.createBuffer(() -> "Diorama bake info readback", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) size * size * 2) : null;
			// The colour finishes the job; the overlay bits and light, read back first, ride along.
			// Both backends run these callbacks in the order the copies were recorded.
			byte[][] info = new byte[2][];
			GpuQueryPool timestamps = t.timestamps;
			long[] recorded = new long[1];
			GpuBuffer drawnFrom = taken;
			job.pending();
			if (infoReadback != null) {
				copyBack(encoder, t.outputInfo, infoReadback, () -> {
					try (GpuBufferSlice.MappedView view = infoReadback.map(true, false)) {
						byte[] both = new byte[size * size * 2];
						view.data().get(both);
						info[0] = wantsInfo ? GpuTileBaker.channel(both, 0) : null;
						info[1] = wantsLight ? GpuTileBaker.channel(both, 1) : null;
					} catch (Throwable e) {
						Diorama.LOGGER.error("Reading back GPU tile overlays {} failed", job.mesh.key, e);
					} finally {
						infoReadback.close();
					}
				});
			}
			copyBack(encoder, t.output, readback, () -> {
				try {
					if (wantsInfo && info[0] == null || wantsLight && info[1] == null) {
						// Overlays or light were asked for and didn't come back: let the tracer bake it.
						job.fail();
						return;
					}
					int[] pixels = new int[size * size];
					try (GpuBufferSlice.MappedView view = readback.map(true, false)) {
						view.data().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels);
					}
					job.done(pixels, info[0], info[1], recorded[0], gpuNanos(timestamps, slot));
				} catch (Throwable e) {
					Diorama.LOGGER.error("Reading back GPU tile {} failed", job.mesh.key, e);
					job.fail();
				} finally {
					try {
						readback.close();
					} finally {
						// The GPU has drawn the bake by now.
						if (drawnFrom != null) {
							t.mapped.give(drawnFrom);
						}
					}
				}
			});
			taken = null;
			// After the copies, so both clocks count them.
			encoder.writeTimestamp(t.timestamps, slot + 1);
			recorded[0] = System.nanoTime() - start;
			GpuTileBaker.recorded(recorded[0]);
		} finally {
			job.free();
			if (taken != null) {
				taken.close();
			}
		}
		return true;
	}

	/**
	 * Copies the texture into the buffer, then runs {@code done} on the render thread once the copy
	 * has finished, in the order the copies were recorded.
	 */
	private static void copyBack(CommandEncoder encoder, GpuTexture texture, GpuBuffer buffer, Runnable done) {
		//? if >=26.4 {
		// From 26.4 a copy takes no callback: a fence queued after it runs the task.
		encoder.copyTextureToBuffer(texture, buffer, 0L, 0);
		RenderSystem.queueFencedTask(done);
		//?} else {
		/*encoder.copyTextureToBuffer(texture, buffer, 0L, done, 0);
		*///?}
	}

	private static long gpuNanos(GpuQueryPool pool, int slot) {
		OptionalLong[] values = pool.getValues(slot, 2);
		if (values[0].isEmpty() || values[1].isEmpty()) {
			return -1;
		}
		return (long) ((values[1].getAsLong() - values[0].getAsLong()) * (double) RenderSystem.getDevice().getDeviceInfo().timestampPeriod());
	}

	// What a ray that never meets a block shows: the tracer's near-black floor.
	private static final Vector4f VOID = new Vector4f(0.01F, 0.01F, 0.015F, 1.0F);
	private static final Vector4f CLEAR = new Vector4f(0, 0, 0, 0);
	/** Nothing tinted yet: no colour added, everything let through. */
	private static final Vector4f NO_TINT = new Vector4f(0, 0, 0, 1);

	private Targets targets() {
		if (this.targets == null) {
			this.targets = new Targets();
		}
		return this.targets;
	}

	/**
	 * A nearest sampler an integer texture can use. Minecraft's OpenGL samplers minify "nearest"
	 * with GL_NEAREST_MIPMAP_LINEAR, which OpenGL doesn't allow on integer textures: drivers that
	 * keep to that (Apple's, Mesa's) read the voxel table as zeros, and lose the sky occlusion.
	 */
	private static GpuSampler integerSampler(GpuDevice device) {
		GpuSampler sampler = device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
		//? if >=26.4 {
		// From 26.4 the OpenGL sampler's class isn't public: its id is read by reflection.
		int gl = 0;
		if (sampler.getClass().getName().equals("com.mojang.renderpearl.backend.opengl.GlSampler")) {
			try {
				java.lang.reflect.Method getId = sampler.getClass().getMethod("getId");
				getId.setAccessible(true);
				gl = (int) getId.invoke(sampler);
			} catch (ReflectiveOperationException | RuntimeException e) {
				Diorama.LOGGER.warn("Couldn't set the GPU bake's voxel sampler to plain nearest; the sky occlusion may be missing on some drivers", e);
			}
		}
		//?} else if >=26.3 {
		/*int gl = sampler instanceof com.mojang.renderpearl.backend.opengl.GlSampler glSampler ? glSampler.getId() : 0;
		*///?} else {
		/*int gl = sampler instanceof com.mojang.blaze3d.opengl.GlSampler glSampler ? glSampler.getId() : 0;
		*///?}
		if (gl != 0) {
			org.lwjgl.opengl.GL33C.glSamplerParameteri(gl, org.lwjgl.opengl.GL33C.GL_TEXTURE_MIN_FILTER, org.lwjgl.opengl.GL33C.GL_NEAREST);
		}
		return sampler;
	}

	/**
	 * Buffers a bake draws from where the CPU wrote them, on Vulkan. A bake has its own until the
	 * GPU has drawn it, a few frames, so several are out at once, and they're kept for the bakes
	 * after: making one new for each bake took half of a bake's time on the render thread.
	 */
	private static final class MappedBuffers {
		private static final int KEPT = 4;
		/** A buffer over this isn't kept: a tile that big is rare. */
		private static final long LARGEST_KEPT = 16L << 20;
		private final ArrayDeque<GpuBuffer> kept = new ArrayDeque<>();

		/** A buffer of at least {@code bytes}: a kept one, else a new one of the megabytes that takes. */
		GpuBuffer take(GpuDevice device, long bytes) {
			for (java.util.Iterator<GpuBuffer> it = this.kept.iterator(); it.hasNext();) {
				GpuBuffer buffer = it.next();
				if (buffer.size() >= bytes) {
					it.remove();
					return buffer;
				}
			}
			long size = (bytes + (1 << 20) - 1 >> 20) << 20;
			if (size <= LARGEST_KEPT) {
				// None holds it: one makes way, so that as tiles get bigger the kept ones do.
				GpuBuffer small = this.kept.poll();
				if (small != null) {
					small.close();
				}
			}
			return device.createBuffer(() -> "Diorama bake data", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE, size);
		}

		void give(GpuBuffer buffer) {
			// Closed already if the draw failed after its readback was queued.
			if (buffer.isClosed()) {
				return;
			}
			if (this.kept.size() < KEPT && buffer.size() <= LARGEST_KEPT) {
				this.kept.add(buffer);
			} else {
				buffer.close();
			}
		}
	}

	/** The textures and buffers every bake reuses. Bakes run one after another in stream order, so one set does. */
	private static final class Targets {
		static final int TIMESTAMPS = 128;
		final GpuTexture shadow;
		final GpuTextureView shadowView;
		//? if <26.3 {
		/*final GpuTexture shadowStandIn;
		final GpuTextureView shadowStandInView;
		*///?}
		final GpuTexture sceneColor;
		final GpuTextureView sceneColorView;
		final GpuTexture sceneAux;
		final GpuTextureView sceneAuxView;
		final GpuTexture tint;
		final GpuTextureView tintView;
		final GpuTexture sceneDepth;
		final GpuTextureView sceneDepthView;
		final GpuTexture waterColor;
		final GpuTextureView waterColorView;
		final GpuTexture waterDepth;
		final GpuTextureView waterDepthView;
		final GpuTexture sky;
		final GpuTextureView skyView;
		final GpuTexture voxels;
		final GpuTextureView voxelsView;
		final GpuSampler voxelSampler;
		//? if <26.3 {
		/*final GpuBuffer voxelUpload;
		*///?}
		final GpuTexture output;
		final GpuTextureView outputView;
		final GpuTexture outputInfo;
		final GpuTextureView outputInfoView;
		final GpuBuffer corners;
		final GpuQueryPool timestamps;
		/**
		 * How a bake's data gets to the GPU. On Vulkan it draws from a buffer mapped for the CPU to
		 * write: written through the encoder, the data is copied to a buffer of the encoder's and
		 * from there to ours on the GPU, which took as long there as drawing the bake. On OpenGL the
		 * encoder's write is the quicker one.
		 */
		final boolean drawsFromMapped;
		final MappedBuffers mapped = new MappedBuffers();
		/**
		 * The data of the bake being drawn where it's written through the encoder, grown to fit and
		 * kept. Making it new for each bake took half of a bake's time on the render thread.
		 */
		private @Nullable GpuBuffer written;

		/** {@link #written} if it holds {@code bytes}, else a new one: the next power of two that does, at least a megabyte. */
		GpuBuffer written(GpuDevice device, long bytes) {
			if (this.written == null || this.written.size() < bytes) {
				// Forgotten before it's closed: if the new one can't be made, the next bake asks again.
				GpuBuffer small = this.written;
				this.written = null;
				if (small != null) {
					small.close();
				}
				long size = Math.max(1L << 20, Long.highestOneBit(Math.max(1, bytes - 1)) << 1);
				this.written = device.createBuffer(() -> "Diorama bake data", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, size);
			}
			return this.written;
		}

		Targets() {
			GpuDevice device = RenderSystem.getDevice();
			int sampled = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST;
			int read = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC;
			int size = Projection.TILE_PIXELS;
			this.shadow = device.createTexture("Diorama bake shadow", sampled, GpuFormat.D32_FLOAT, SHADOW_SIZE, SHADOW_SIZE, 1, 1);
			this.shadowView = device.createTextureView(this.shadow);
			//? if <26.3 {
			/*this.shadowStandIn = device.createTexture("Diorama bake shadow stand-in", GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.R8_UNORM, SHADOW_SIZE, SHADOW_SIZE, 1, 1);
			this.shadowStandInView = device.createTextureView(this.shadowStandIn);
			*///?}
			this.sceneColor = device.createTexture("Diorama bake scene", sampled, GpuFormat.RGBA16_FLOAT, SCENE, SCENE, 1, 1);
			this.sceneColorView = device.createTextureView(this.sceneColor);
			this.sceneAux = device.createTexture("Diorama bake scene aux", sampled, GpuFormat.RGBA16_FLOAT, SCENE, SCENE, 1, 1);
			this.sceneAuxView = device.createTextureView(this.sceneAux);
			this.tint = device.createTexture("Diorama bake tint", sampled, GpuFormat.RGBA16_FLOAT, SCENE, SCENE, 1, 1);
			this.tintView = device.createTextureView(this.tint);
			this.sceneDepth = device.createTexture("Diorama bake scene depth", sampled, GpuFormat.D32_FLOAT, SCENE, SCENE, 1, 1);
			this.sceneDepthView = device.createTextureView(this.sceneDepth);
			this.waterColor = device.createTexture("Diorama bake water", sampled, GpuFormat.RGBA16_FLOAT, SCENE, SCENE, 1, 1);
			this.waterColorView = device.createTextureView(this.waterColor);
			this.waterDepth = device.createTexture("Diorama bake water depth", sampled, GpuFormat.D32_FLOAT, SCENE, SCENE, 1, 1);
			this.waterDepthView = device.createTextureView(this.waterDepth);
			this.sky = device.createTexture("Diorama bake sky", sampled, GpuFormat.R8_UNORM, SKY_WIDTH, SKY_HEIGHT, 1, 1);
			this.skyView = device.createTextureView(this.sky);
			this.voxels = device.createTexture(
				"Diorama bake voxels", GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, GpuFormat.R32_UINT, VOXEL_WIDTH, VOXEL_HEIGHT, 1, 1
			);
			this.voxelsView = device.createTextureView(this.voxels);
			this.voxelSampler = integerSampler(device);
			//? if <26.3 {
			/*this.voxelUpload = device.createBuffer(
				() -> "Diorama bake voxel upload", GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_COPY_DST, (long) VOXEL_WIDTH * VOXEL_HEIGHT * 4
			);
			*///?}
			this.output = device.createTexture("Diorama bake output", read, GpuFormat.RGBA8_UNORM, size, size, 1, 1);
			this.outputView = device.createTextureView(this.output);
			// Overlay bits in red, block light in green.
			this.outputInfo = device.createTexture("Diorama bake output overlays", read, GpuFormat.RG8_UNORM, size, size, 1, 1);
			this.outputInfoView = device.createTextureView(this.outputInfo);
			ByteBuffer corners = MemoryUtil.memAlloc(16);
			try {
				// (0,0), (1,0), (1,1), (0,1): round the quad, as the shared quad indices expect.
				corners.put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0);
				corners.put((byte) 255).put((byte) 0).put((byte) 0).put((byte) 0);
				corners.put((byte) 255).put((byte) 255).put((byte) 0).put((byte) 0);
				corners.put((byte) 0).put((byte) 255).put((byte) 0).put((byte) 0);
				corners.flip();
				this.corners = device.createBuffer(() -> "Diorama bake corners", GpuBuffer.USAGE_VERTEX, corners);
			} finally {
				MemoryUtil.memFree(corners);
			}
			this.drawsFromMapped = device.getDeviceInfo().backendName().equals("Vulkan");
			this.timestamps = device.createTimestampQueryPool(TIMESTAMPS);
		}
	}
}
//?}
