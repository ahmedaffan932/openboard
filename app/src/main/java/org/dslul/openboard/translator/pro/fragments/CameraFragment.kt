package org.dslul.openboard.translator.pro.fragments

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.animation.Animation
import android.view.animation.LinearInterpolator
import android.view.animation.RotateAnimation
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.dslul.openboard.inputmethod.latin.R
import org.dslul.openboard.inputmethod.latin.databinding.FragmentCameraBinding
import org.dslul.openboard.objects.CameraMisc
import org.dslul.openboard.objects.CameraMisc.getCameraFace
import org.dslul.openboard.objects.CameraMisc.getFlash
import org.dslul.openboard.objects.CameraMisc.setFlash
import org.dslul.openboard.translator.pro.CameraPermissionActivity
import org.dslul.openboard.translator.pro.LanguageSelectorActivity
import org.dslul.openboard.translator.pro.OCRActivity
import org.dslul.openboard.translator.pro.SettingsActivity
import org.dslul.openboard.translator.pro.classes.Misc
import java.io.File
import java.util.Locale

class CameraFragment : Fragment(R.layout.fragment_camera) {
    private var imageCapture: ImageCapture? = null
    private var cameraStart: Job? = null
    private var viewBinding: FragmentCameraBinding? = null
    private val binding get() = requireNotNull(viewBinding)

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) {
                CameraMisc.fileUri = uri
                val intent =
                    Intent(requireContext(), OCRActivity::class.java)
                intent.putExtra(CameraMisc.uri, uri.toString())
                intent.putExtra(CameraMisc.typeGallery, true)
                startActivity(intent)
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewBinding = FragmentCameraBinding.bind(view)
        Misc.isItemClicked = true

        // Round the preview's corners with the viewfinder's (android:clipToOutline needs API 31).
        binding.flViewfinder.clipToOutline = true

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(requireContext(), SettingsActivity::class.java))
        }

        binding.btnFlashOCR.setOnClickListener {
            requireContext().setFlash(!requireContext().getFlash())
            showFlashIcon()
            imageCapture?.flashMode = flashMode()
        }

        binding.btnGallery.setOnClickListener {
            openImagePickerForOCR()
        }

        showFlashIcon()
        binding.btnCapture.setOnClickListener {
            if (!hasCameraPermission()) {
                requestCameraPermission()
            } else {
                imageCapture?.let { takePhoto(it) } ?: startCamera()
            }
        }

        binding.ivSwitchLanguages.setOnClickListener {
            if (Misc.getLanguageFrom(requireActivity()) != Misc.defaultLanguage) {
                val rotate = RotateAnimation(
                    0F, 180F, Animation.RELATIVE_TO_SELF,
                    0.5f, Animation.RELATIVE_TO_SELF, 0.5f
                )
                rotate.duration = 150
                rotate.interpolator = LinearInterpolator()
                val image = binding.ivSwitchLanguages
                image.startAnimation(rotate)

                Misc.zoomOutView(binding.llLanguageTo, requireActivity(), 150)
                Misc.zoomOutView(binding.llLanguageFrom, requireActivity(), 150)

                viewLifecycleOwner.lifecycleScope.launch {
                    delay(150)
                    val temp = Misc.getLanguageFrom(requireActivity())
                    Misc.setLanguageFrom(requireActivity(), Misc.getLanguageTo(requireActivity()))
                    Misc.setLanguageTo(requireActivity(), temp)

                    setSelectedLng()

                    Misc.zoomInView(binding.llLanguageTo, requireActivity(), 150)
                    Misc.zoomInView(binding.llLanguageFrom, requireActivity(), 150)

                }
            } else {
                Toast.makeText(
                    requireContext(),
                    resources.getString(R.string.please_select_language_you_want_to_translate),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.llLanguageFrom.setOnClickListener {
            val intent = Intent(requireContext(), LanguageSelectorActivity::class.java)
            intent.putExtra(Misc.lngTo, false)
            startActivity(intent)
        }

        binding.llLanguageTo.setOnClickListener {
            startActivity(Intent(requireContext(), LanguageSelectorActivity::class.java))
        }

        if (!hasCameraPermission()) requestCameraPermission()
    }

    private fun hasCameraPermission() =
        requireContext().checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        startActivity(Intent(requireContext(), CameraPermissionActivity::class.java))
    }

    private fun flashMode() =
        if (requireContext().getFlash()) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF

    private fun startCamera() {
        if (imageCapture != null || cameraStart?.isActive == true) return
        val owner = viewLifecycleOwner
        val context = requireContext()
        val binding = binding
        binding.btnCapture.isEnabled = false
        cameraStart = owner.lifecycleScope.launch {
            try {
                val provider = ProcessCameraProvider.awaitInstance(context)
                val preview = Preview.Builder().build()
                preview.setSurfaceProvider(binding.cameraView.surfaceProvider)
                val capture = ImageCapture.Builder().setFlashMode(flashMode()).build()
                val selector = if (context.getCameraFace()) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
                provider.bindToLifecycle(owner, selector, preview, capture)
                imageCapture = capture
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(Misc.logKey, "Could not open the camera", e)
                Toast.makeText(context, R.string.sorry_some_erroe_occurred_please_try_againg, Toast.LENGTH_SHORT).show()
            } finally {
                binding.btnCapture.isEnabled = true
            }
        }
    }

    private fun takePhoto(capture: ImageCapture) {
        val binding = binding
        val context = requireContext()
        val owner = viewLifecycleOwner
        val file = File(context.externalMediaDirs.firstOrNull(), ".CameraApp - ${System.currentTimeMillis()}.jpg")
        binding.btnCapture.isEnabled = false
        binding.ocrFragmentPB.visibility = View.VISIBLE
        capture.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
                    binding.ocrFragmentPB.visibility = View.GONE
                    binding.btnCapture.isEnabled = true
                    if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        CameraMisc.fileUri = file.toUri()
                        startActivity(Intent(context, OCRActivity::class.java).apply {
                            putExtra(CameraMisc.uri, file.path)
                            putExtra(CameraMisc.typeGallery, false)
                        })
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
                    binding.ocrFragmentPB.visibility = View.GONE
                    binding.btnCapture.isEnabled = true
                    Log.e(Misc.logKey, "Could not capture the image", exception)
                    Toast.makeText(context, R.string.sorry_some_erroe_occurred_please_try_againg, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    /** Zap while the flash is on, crossed-out zap while it is off. */
    private fun showFlashIcon() {
        binding.btnFlashOCR.setImageResource(
            if (requireContext().getFlash()) R.drawable.ic_ui_zap else R.drawable.ic_ui_zap_off
        )
    }

    private fun setSelectedLng() {
        if (Misc.getLanguageFrom(requireActivity()) == Misc.defaultLanguage) {
            binding.tvLanguageFrom.text = resources.getString(R.string.detect)
            binding.flagFrom.setImageResource(Misc.getFlag(requireActivity(), "100"))

        } else {
            binding.tvLanguageFrom.text =
                Locale(Misc.getLanguageFrom(requireActivity())).displayName
            binding.flagFrom.setImageResource(
                Misc.getFlag(
                    requireActivity(),
                    Misc.getLanguageFrom(requireActivity())
                )
            )
        }

        binding.tvLanguageTo.text = Locale(Misc.getLanguageTo(requireActivity())).displayName
        binding.flagTo.setImageResource(
            Misc.getFlag(
                requireActivity(),
                Misc.getLanguageTo(requireActivity())
            )
        )
    }

    override fun onResume() {
        super.onResume()
        setSelectedLng()
        if (hasCameraPermission()) startCamera()
        orientationListener.enable()
    }

    override fun onPause() {
        orientationListener.disable()
        super.onPause()
    }

    override fun onDestroyView() {
        viewBinding = null
        imageCapture = null
        cameraStart = null
        super.onDestroyView()
    }

    /**
     * The screen is locked to portrait, so CameraX assumed every photo was taken upright. This
     * keeps the capture's rotation in step with how the phone is actually held, so a landscape
     * photo is saved (and shown in the cropper) the right way up. OCRActivity also turns text
     * upright itself, which covers gallery images.
     */
    private val orientationListener by lazy {
        object : OrientationEventListener(requireContext()) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                imageCapture?.targetRotation = when (orientation) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
            }
        }
    }

    private fun openImagePickerForOCR() {
        pickImageLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }
}
