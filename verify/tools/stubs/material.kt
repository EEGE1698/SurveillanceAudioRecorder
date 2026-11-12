package com.google.android.material.button
import android.content.Context
import android.widget.Button
import android.widget.LinearLayout
open class MaterialButton(context: Context) : Button(context) {
    fun setIconResource(resId: Int) {}
    companion object { const val GONE: Int = 8; const val VISIBLE: Int = 0 }
}
open class MaterialButtonToggleGroup(context: Context) : LinearLayout(context) {
    val checkedButtonId: Int = -1
    fun addOnButtonCheckedListener(listener: OnButtonCheckedListener) {}
    fun interface OnButtonCheckedListener {
        fun onButtonChecked(group: MaterialButtonToggleGroup?, checkedId: Int, isChecked: Boolean)
    }
}
