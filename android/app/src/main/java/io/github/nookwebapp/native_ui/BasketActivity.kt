package io.github.nookwebapp.native_ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

// "Nook link basket" in the phone's share list (next to "Nook", which makes a post or a message): the links of the sites that can be saved from go quietly
// into the basket of /media and /audio and the phone is back in the app that shared them, with nothing shown. Anything else shared here is not kept.
class BasketActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = listOfNotNull(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getStringExtra(Intent.EXTRA_TEXT)).joinToString("\n")
        val links = MediaGrab.clipboardLinks(text)
        if (links.isEmpty()) Toast.makeText(this, "No link to save here", Toast.LENGTH_SHORT).show() else {
            val left = LinkBasket.add(applicationContext, links)
            if (left > 0) Toast.makeText(this, if (left == 1) "The link basket is full, that link was not kept" else "The link basket is full, $left links were not kept", Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
