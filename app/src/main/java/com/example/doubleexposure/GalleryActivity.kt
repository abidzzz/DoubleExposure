package com.example.doubleexposure

import android.content.ContentUris
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Executors

/** Thumbnails of the photos saved by this app. Tap one to open it in the system viewer. */
class GalleryActivity : AppCompatActivity() {

    private val loader = Executors.newFixedThreadPool(2)
    private val photos = ArrayList<Uri>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        contentResolver.query(
            base,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
            arrayOf("Pictures/DoubleExposure%"),
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { c ->
            while (c.moveToNext()) photos.add(ContentUris.withAppendedId(base, c.getLong(0)))
        }
        if (photos.isEmpty()) {
            Toast.makeText(this, "No photos yet", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val gap = (2 * resources.displayMetrics.density).toInt()
        val cell = (resources.displayMetrics.widthPixels - 2 * gap) / 3
        setContentView(GridView(this).apply {
            setBackgroundColor(Color.BLACK)
            numColumns = 3
            horizontalSpacing = gap
            verticalSpacing = gap
            adapter = object : BaseAdapter() {
                override fun getCount() = photos.size
                override fun getItem(i: Int) = photos[i]
                override fun getItemId(i: Int) = i.toLong()
                override fun getView(i: Int, v: View?, parent: ViewGroup): View {
                    val iv = (v as? ImageView) ?: ImageView(this@GalleryActivity).apply {
                        layoutParams = AbsListView.LayoutParams(cell, cell)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                    }
                    val uri = photos[i]
                    iv.setImageBitmap(null)
                    iv.tag = uri
                    loader.execute {
                        val bmp = try {
                            contentResolver.loadThumbnail(uri, Size(cell, cell), null)
                        } catch (e: Exception) {
                            null
                        }
                        runOnUiThread { if (iv.tag == uri) iv.setImageBitmap(bmp) }
                    }
                    return iv
                }
            }
            setOnItemClickListener { _, _, i, _ ->
                startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(photos[i], "image/jpeg")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                )
            }
        })
    }

    override fun onDestroy() {
        super.onDestroy()
        loader.shutdownNow()
    }
}
