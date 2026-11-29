package io.legado.app.ui.book.read.config

import android.os.Bundle
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.databinding.ActivityAloudSoundSettingsBinding
import io.legado.app.utils.viewbindingdelegate.viewBinding

/** 「音效与背景音乐」二级设置页：承载 [AloudSoundPrefFragment]。 */
class AloudSoundSettingsActivity : BaseActivity<ActivityAloudSoundSettingsBinding>() {

    override val binding by viewBinding(ActivityAloudSoundSettingsBinding::inflate)

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragment_container, AloudSoundPrefFragment())
                .commit()
        }
    }
}
